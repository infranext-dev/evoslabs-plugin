package com.evoslabs.plugin.link;

import com.evoslabs.plugin.EvosLabsPlugin;
import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.api.EvosApiClient;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.sync.SyncPoller;
import com.evoslabs.plugin.util.PluginScheduler;

import java.util.function.Consumer;
import java.util.function.Supplier;

/** The pair/unpair operations behind /evos link and /evos unlink. */
public final class LinkService {

    private final EvosLabsPlugin plugin;
    private final PluginScheduler scheduler;
    private final Supplier<EvosApiClient> api;
    private final ServerTokenStore tokens;
    private final SyncPoller poller;
    private final Supplier<PluginSettings> settings;

    public LinkService(
            EvosLabsPlugin plugin,
            PluginScheduler scheduler,
            Supplier<EvosApiClient> api,
            ServerTokenStore tokens,
            SyncPoller poller,
            Supplier<PluginSettings> settings
    ) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.api = api;
        this.tokens = tokens;
        this.poller = poller;
        this.settings = settings;
    }

    /**
     * Redeem a pairing code. The token is written only after the backend
     * confirms the code, and it is never printed back to chat.
     */
    public void link(String code, Consumer<String> failure, Consumer<LinkResult> success) {
        scheduler.runAsync(() -> {
            ApiTypes.ServerInfo info = ServerFingerprint.capture(
                    settings.get().serverName(),
                    plugin.getDescription().getVersion()
            );
            try {
                // Send the old token so the backend can revoke the previous
                // project's link instead of leaving it pointing at a server
                // that now belongs to another project.
                String previousToken = tokens.read().orElse(null);
                ApiTypes.LinkResponse response = api.get().link(code, previousToken, info);
                tokens.write(response.token);
                poller.resetView();
                scheduler.runOnMain(() -> success.accept(new LinkResult(
                        response.project == null ? "project" : response.project.name,
                        response.warnings
                )));
            } catch (ApiException exception) {
                replyMain(failure, "Could not link: " + exception.getMessage());
            } catch (java.io.IOException exception) {
                replyMain(failure, "Could not reach the EvosLabs API. Check api.url and your connection.");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Best-effort revoke, then forget the token locally. */
    public void unlink(Consumer<String> reply) {
        String token = tokens.read().orElse(null);
        if (token == null) {
            replyMain(reply, "This server is not linked.");
            return;
        }
        scheduler.runAsync(() -> {
            try {
                api.get().unlink(token);
            } catch (Exception ignored) {
                // Offline or already revoked: the local token still goes.
            }
            tokens.clear();
            poller.resetView();
            replyMain(reply, "Server unlinked. Scripts already on disk are left in place.");
        });
    }

    private void replyMain(Consumer<String> reply, String message) {
        scheduler.runOnMain(() -> reply.accept(message));
    }

    public record LinkResult(String projectName, java.util.List<ApiTypes.Warning> warnings) {
    }
}
