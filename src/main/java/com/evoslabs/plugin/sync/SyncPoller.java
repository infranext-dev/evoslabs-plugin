package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.EvosLabsPlugin;
import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.api.EvosApi;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.ServerFingerprint;
import com.evoslabs.plugin.link.ServerTokenStore;
import org.bukkit.Bukkit;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * The 5-second heartbeat. Each poll reports the server's real versions and
 * claims at most one job; there is no inbound connection to the server.
 */
public final class SyncPoller {

    private final EvosLabsPlugin plugin;
    private final Supplier<PluginSettings> settings;
    private final ServerTokenStore tokenStore;
    private final EvosApi api;
    private final SyncJobRunner runner;

    private final AtomicBoolean polling = new AtomicBoolean();
    private BukkitTask task;

    private volatile long lastSeenAt;
    private volatile String projectId;
    private volatile ApiTypes.Manifest manifest;
    private volatile ApiTypes.ServerInfo info;
    private volatile String lastError;
    private long lastNetworkLog;

    public SyncPoller(
            EvosLabsPlugin plugin,
            Supplier<PluginSettings> settings,
            ServerTokenStore tokenStore,
            EvosApi api,
            SyncJobRunner runner
    ) {
        this.plugin = plugin;
        this.settings = settings;
        this.tokenStore = tokenStore;
        this.api = api;
        this.runner = runner;
    }

    public void start() {
        stop();
        long period = settings.get().pollIntervalSeconds() * 20L;
        task = Bukkit.getScheduler().runTaskTimerAsynchronously(
                plugin, this::tick, 20L, Math.max(40L, period));
    }

    public void stop() {
        if (task != null) {
            task.cancel();
            task = null;
        }
    }

    /** Ask the backend to queue a job now (/evos sync). */
    public void requestSync(Consumer<String> reply) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            String token = tokenStore.read().orElse(null);
            if (token == null) {
                replyMain(reply, "This server is not linked. Use /evos link <code>.");
                return;
            }
            try {
                api.requestSync(token);
                replyMain(reply, "Sync queued. The plugin will pick it up on the next poll.");
            } catch (ApiException exception) {
                replyMain(reply, "Could not queue a sync: " + exception.getMessage());
            } catch (IOException | InterruptedException exception) {
                if (exception instanceof InterruptedException) Thread.currentThread().interrupt();
                replyMain(reply, "Could not reach the EvosLabs API.");
            }
        });
    }

    private void replyMain(Consumer<String> reply, String message) {
        Bukkit.getScheduler().runTask(plugin, () -> reply.accept(message));
    }

    private void tick() {
        if (!polling.compareAndSet(false, true)) return;
        try {
            pollOnce();
        } finally {
            polling.set(false);
        }
    }

    private void pollOnce() {
        String token = tokenStore.read().orElse(null);
        if (token == null) return;
        if (runner.isRunning()) return;

        PluginSettings current = settings.get();
        ApiTypes.ServerInfo fingerprint = ServerFingerprint.capture(
                current.serverName(), plugin.getPluginMeta().getVersion());
        try {
            ApiTypes.PollResponse response = api.poll(token, fingerprint);
            lastSeenAt = System.currentTimeMillis();
            projectId = response.projectId;
            manifest = response.manifest;
            info = fingerprint;
            lastError = null;
            if (response.job != null) {
                ApiTypes.JobRef job = response.job;
                String jobProject = response.projectId;
                Bukkit.getScheduler().runTask(plugin, () -> runner.run(jobProject, job));
            }
        } catch (ApiException exception) {
            if (exception.isUnauthorized()) {
                tokenStore.clear();
                lastError = "The link was revoked. Run /evos link <code> with a new code.";
                plugin.getLogger().warning(lastError);
            } else if (exception.isRelinkRequired()) {
                tokenStore.clear();
                lastError = "The EvosLabs project no longer exists. Link this server again.";
                plugin.getLogger().warning(lastError);
            } else {
                lastError = exception.getMessage();
                logNetworkError(Level.WARNING, "Poll failed: " + exception.getMessage());
            }
        } catch (IOException exception) {
            lastError = "Could not reach the EvosLabs API.";
            logNetworkError(Level.WARNING, "Poll failed: " + exception.getMessage());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    /** One line a minute, not one every five seconds. */
    private void logNetworkError(Level level, String message) {
        long now = System.currentTimeMillis();
        if (now - lastNetworkLog < 60_000) return;
        lastNetworkLog = now;
        plugin.getLogger().log(level, message);
    }

    public boolean linked() {
        return tokenStore.read().isPresent();
    }

    public long lastSeenAt() {
        return lastSeenAt;
    }

    public String projectId() {
        return projectId;
    }

    public ApiTypes.Manifest manifest() {
        return manifest;
    }

    public ApiTypes.ServerInfo info() {
        return info;
    }

    public String lastError() {
        return lastError;
    }

    public void resetView() {
        lastSeenAt = 0;
        projectId = null;
        manifest = null;
        info = null;
        lastError = null;
    }
}
