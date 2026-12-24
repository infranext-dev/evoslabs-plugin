package com.evoslabs.plugin;

import com.evoslabs.plugin.api.EvosApi;
import com.evoslabs.plugin.api.EvosApiClient;
import com.evoslabs.plugin.command.EvosCommand;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.LinkService;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.sync.SyncJobRunner;
import com.evoslabs.plugin.sync.SyncPoller;
import com.evoslabs.plugin.sync.SyncStateStore;
import com.evoslabs.plugin.util.BukkitPluginScheduler;
import com.evoslabs.plugin.util.PluginScheduler;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.function.Supplier;

/** EvosLabs Paper plugin entry point. */
public final class EvosLabsPlugin extends JavaPlugin {

    private volatile PluginSettings settings;
    private PluginScheduler scheduler;
    private ServerTokenStore tokenStore;
    private SyncStateStore stateStore;
    private EvosApi api;
    private SyncJobRunner jobRunner;
    private SyncPoller poller;
    private LinkService links;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        settings = PluginSettings.load(getConfig());

        scheduler = new BukkitPluginScheduler(this);
        tokenStore = new ServerTokenStore(getDataFolder().toPath());
        stateStore = new SyncStateStore(getDataFolder().toPath());
        EvosApi generationApi = new EvosApi(settings.apiUrl(), getDescription().getVersion());
        api = generationApi;
        Supplier<EvosApiClient> apiSupplier = () -> generationApi;

        jobRunner = new SyncJobRunner(
                this,
                scheduler,
                () -> settings,
                tokenStore,
                stateStore,
                apiSupplier,
                getDataFolder().toPath().resolve("backups")
        );
        poller = new SyncPoller(this, scheduler, () -> settings, tokenStore, apiSupplier, jobRunner);
        links = new LinkService(this, scheduler, apiSupplier, tokenStore, poller, () -> settings);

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

        poller.start();
        getLogger().info(tokenStore.read().isPresent()
                ? "EvosLabs enabled; this server is linked and polling for jobs."
                : "EvosLabs enabled; link this server with /evos link <code>.");
    }

    @Override
    public void onDisable() {
        if (poller != null) poller.stop();
        if (api != null) api.close();
        getLogger().info("EvosLabs disabled.");
    }

    /**
     * /evos reload. Rebuilds the API client so an api.url change takes effect,
     * and restarts the poll timer with the new interval.
     */
    public void reloadPlugin() {
        reloadConfig();
        settings = PluginSettings.load(getConfig());

        poller.stop();
        api.close();
        EvosApi generationApi = new EvosApi(settings.apiUrl(), getDescription().getVersion());
        api = generationApi;
        Supplier<EvosApiClient> apiSupplier = () -> generationApi;
        jobRunner = new SyncJobRunner(
                this,
                scheduler,
                () -> settings,
                tokenStore,
                stateStore,
                apiSupplier,
                getDataFolder().toPath().resolve("backups")
        );
        poller = new SyncPoller(this, scheduler, () -> settings, tokenStore, apiSupplier, jobRunner);
        links = new LinkService(this, scheduler, apiSupplier, tokenStore, poller, () -> settings);
        poller.start();
    }

    public PluginSettings settings() {
        return settings;
    }

    public ServerTokenStore tokenStore() {
        return tokenStore;
    }

    public SyncStateStore stateStore() {
        return stateStore;
    }

    public SyncPoller poller() {
        return poller;
    }

    public LinkService links() {
        return links;
    }
}
