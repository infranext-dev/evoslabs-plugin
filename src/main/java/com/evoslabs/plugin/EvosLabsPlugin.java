package com.evoslabs.plugin;

import com.evoslabs.plugin.api.EvosApi;
import com.evoslabs.plugin.command.EvosCommand;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.console.ConsoleCommandService;
import com.evoslabs.plugin.console.ConsoleLogStream;
import com.evoslabs.plugin.console.ConsoleService;
import com.evoslabs.plugin.console.ConsoleSession;
import com.evoslabs.plugin.console.ConsoleStateStore;
import com.evoslabs.plugin.console.ConsoleUrls;
import com.evoslabs.plugin.console.JdkConsoleTransport;
import com.evoslabs.plugin.enforce.EnforcementGate;
import com.evoslabs.plugin.link.LinkService;
import com.evoslabs.plugin.link.ServerFingerprint;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.sync.SyncJobRunner;
import com.evoslabs.plugin.sync.SyncPoller;
import com.evoslabs.plugin.redact.EncryptedVault;
import com.evoslabs.plugin.redact.Redactor;
import com.evoslabs.plugin.redact.VaultSecretSink;
import com.evoslabs.plugin.redact.WriteValidator;
import com.evoslabs.plugin.sync.SyncStateStore;
import com.evoslabs.plugin.util.BukkitPluginScheduler;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

/** EvosLabs Paper plugin entry point. */
public final class EvosLabsPlugin extends JavaPlugin {
    private PluginLifecycle lifecycle;
    private EnforcementGate enforcementGate;
    private EncryptedVault secretVault;
    private Redactor redactor;
    private WriteValidator writeValidator;
    private ConsoleService consoleService;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        initEnforcement();
        PluginSettings initialSettings = PluginSettings.load(getConfig());
        lifecycle = new PluginLifecycle(
                initialSettings,
                () -> {
                    reloadConfig();
                    return PluginSettings.load(getConfig());
                },
                settings -> new EvosApi(settings.apiUrl(), getDescription().getVersion()),
                new ServerTokenStore(getDataFolder().toPath()),
                new SyncStateStore(getDataFolder().toPath()),
                getDataFolder().toPath().resolve("backups"),
                getDescription().getVersion(),
                getLogger(),
                () -> new BukkitPluginScheduler(this),
                (scheduler, settings, tokens, states, api, backupRoot) -> new SyncJobRunner(
                        this, scheduler, settings, tokens, states, api, backupRoot),
                (settings, version) -> ServerFingerprint.capture(settings.serverName(), version),
                System::currentTimeMillis
        );

        PluginCommand command = getCommand("evos");
        if (command != null) {
            EvosCommand executor = new EvosCommand(this);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }

        PluginManager plugins = getServer().getPluginManager();
        if (plugins.getPlugin("Skript") == null) {
            getLogger().warning("Skript is not installed. Linking works, but scripts cannot be loaded until it is.");
        }

        lifecycle.start();
        startConsole();
        getLogger().info(lifecycle.tokenStore().read().isPresent()
                ? "EvosLabs enabled; this server is linked and polling for jobs."
                : "EvosLabs enabled; link this server with /evos link <code>.");
    }

    private void initEnforcement() {
        try {
            java.nio.file.Path dataFolder = getDataFolder().toPath();
            java.nio.file.Path serverRoot = dataFolder.getParent() != null && dataFolder.getParent().getParent() != null
                    ? dataFolder.getParent().getParent()
                    : dataFolder;
            secretVault = new EncryptedVault(dataFolder);
            redactor = new Redactor(secretVault);
            writeValidator = new WriteValidator(secretVault);
            enforcementGate = EnforcementGate.open(
                    serverRoot, dataFolder, System::currentTimeMillis, new VaultSecretSink(secretVault));
        } catch (IOException | RuntimeException exception) {
            getLogger().severe("EvosLabs enforcement scope could not start: " + exception.getMessage());
        }
    }

    private void startConsole() {
        try {
            PluginSettings settings = lifecycle.settings();
            if (!settings.consoleEnabled()) return;
            ConsoleStateStore stateStore = new ConsoleStateStore(getDataFolder().toPath(), getLogger());
            com.evoslabs.plugin.util.PluginScheduler scheduler = lifecycle.scheduler();
            ConsoleCommandService.CommandExecutor executor = classification -> {
                CompletableFuture<ConsoleCommandService.Execution> result = new CompletableFuture<>();
                Runnable dispatch = () -> {
                    try {
                        boolean dispatched = Bukkit.dispatchCommand(
                                Bukkit.getConsoleSender(), classification.unwrapped());
                        result.complete(dispatched
                                ? ConsoleCommandService.Execution.ok("dispatched")
                                : ConsoleCommandService.Execution.failed("command returned false"));
                    } catch (Throwable failure) {
                        result.completeExceptionally(failure);
                    }
                };
                try {
                    scheduler.runOnMain(dispatch);
                } catch (RuntimeException rejection) {
                    if (scheduler.isMainThread()) {
                        dispatch.run();
                    } else {
                        result.completeExceptionally(rejection);
                    }
                }
                return result;
            };
            ConsoleCommandService commands = new ConsoleCommandService(
                    stateStore, executor, enforcementGate, System::currentTimeMillis);
            ConsoleSession session = new ConsoleSession(
                    ConsoleUrls.consoleUri(settings.apiUrl()),
                    () -> lifecycle.tokenStore().read().orElse(null),
                    new JdkConsoleTransport(),
                    scheduler,
                    stateStore,
                    commands,
                    settings.consoleRingCapacity(),
                    settings.consoleHeartbeatMs(),
                    settings.consoleBatchMs(),
                    settings.consoleBatchLines(),
                    getLogger(),
                    System::currentTimeMillis
            );
            ConsoleLogStream logStream = new ConsoleLogStream(
                    Bukkit.getLogger(), stateStore, redactor, session::submitLines,
                    System::currentTimeMillis, settings.consoleBatchLines());
            consoleService = new ConsoleService(
                    scheduler, lifecycle::settings, lifecycle.tokenStore(), lifecycle::api,
                    session, logStream, getLogger());
            consoleService.start();
        } catch (Throwable failure) {
            getLogger().warning("Console WebSocket could not start: " + failure.getMessage());
        }
    }

    public EnforcementGate enforcementGate() {
        return enforcementGate;
    }

    public Redactor redactor() {
        return redactor;
    }

    public WriteValidator writeValidator() {
        return writeValidator;
    }

    @Override
    public void onDisable() {
        // Close starts on main and never waits for network or a reload future.
        // Repeated main close remains available to repair deferred Skript cleanup.
        if (consoleService != null) consoleService.close();
        if (lifecycle != null) lifecycle.close();
        getLogger().info("EvosLabs disabled.");
    }

    /** Reload configuration only when no sync, poll, request, or link work is active. */
    public boolean reloadPlugin() {
        return lifecycle != null && lifecycle.reload();
    }

    public PluginSettings settings() {
        return lifecycle == null ? null : lifecycle.settings();
    }

    public ServerTokenStore tokenStore() {
        return lifecycle == null ? null : lifecycle.tokenStore();
    }

    public SyncStateStore stateStore() {
        return lifecycle == null ? null : lifecycle.stateStore();
    }

    public SyncPoller poller() {
        return lifecycle == null ? null : lifecycle.poller();
    }

    public LinkService links() {
        return lifecycle == null ? null : lifecycle.links();
    }

    public ConsoleService consoleService() {
        return consoleService;
    }
}
