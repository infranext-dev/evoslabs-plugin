package com.evoslabs.plugin;

import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.api.EvosApiClient;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.LinkService;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.sync.JobRunner;
import com.evoslabs.plugin.sync.SyncPoller;
import com.evoslabs.plugin.sync.SyncStateStore;
import com.evoslabs.plugin.util.PluginScheduler;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Pure owner of the plugin's service identities and API generations.
 *
 * <p>The claim lock serializes poller/link acceptance and runner claims with
 * main-only reload/close. A successful reload therefore has no old-generation
 * operation at its linearization point; new claims cannot acquire the old
 * client while the swap is in progress.</p>
 */
public final class PluginLifecycle {
    private final Object claimLock = new Object();
    private final ServerTokenStore tokenStore;
    private final SyncStateStore stateStore;
    private final Supplier<PluginSettings> settingsSupplier;
    private final Supplier<EvosApiClient> apiSupplier;
    private final Supplier<PluginSettings> settingsReloader;
    private final Function<PluginSettings, EvosApiClient> apiFactory;
    private final PluginScheduler scheduler;
    private final JobRunner runner;
    private final SyncPoller poller;
    private final LinkService links;
    private final Set<CompletableFuture<Void>> retiredApiCloses = ConcurrentHashMap.newKeySet();

    private volatile PluginSettings settings;
    private volatile EvosApiClient currentApi;

    /* Guarded by claimLock. */
    private boolean closed;
    private boolean closeInitialized;
    private CompletableFuture<Void> closeFuture;

    public PluginLifecycle(
            PluginSettings initialSettings,
            Supplier<PluginSettings> settingsReloader,
            Function<PluginSettings, EvosApiClient> apiFactory,
            ServerTokenStore tokenStore,
            SyncStateStore stateStore,
            Path backupRoot,
            String pluginVersion,
            Logger logger,
            Supplier<PluginScheduler> schedulerFactory,
            RunnerFactory runnerFactory,
            BiFunction<PluginSettings, String, ApiTypes.ServerInfo> fingerprintFactory,
            LongSupplier clock
    ) {
        this.tokenStore = tokenStore;
        this.stateStore = stateStore;
        this.settingsReloader = settingsReloader;
        this.apiFactory = apiFactory;
        this.settings = initialSettings;
        this.settingsSupplier = () -> settings;
        this.currentApi = apiFactory.apply(initialSettings);
        this.apiSupplier = () -> currentApi;
        this.scheduler = schedulerFactory.get();

        JobRunner delegate = runnerFactory.create(
                scheduler, settingsSupplier, tokenStore, stateStore, apiSupplier, backupRoot);
        this.runner = new SerializedRunner(claimLock, delegate);
        Supplier<ApiTypes.ServerInfo> fingerprint =
                () -> fingerprintFactory.apply(settings, pluginVersion);
        this.poller = new SyncPoller(
                scheduler, settingsSupplier, tokenStore, apiSupplier, runner,
                fingerprint, logger, claimLock, clock);
        this.links = new LinkService(
                scheduler, apiSupplier, tokenStore, poller, settingsSupplier,
                fingerprint, claimLock);
    }

    public void start() {
        poller.start();
    }

    /**
     * Main-only idle reload. False returns before settings, services, timers,
     * or API generations are touched. Identities are retained on success.
     */
    public boolean reload() {
        requireMain();
        synchronized (claimLock) {
            if (closed) return false;
            if (runner.isRunning() || poller.isBusy() || links.isBusy()) return false;

            PluginSettings reloaded = settingsReloader.get();
            if (reloaded == null) throw new IllegalStateException("No reloaded settings available");
            EvosApiClient replacement = apiFactory.apply(reloaded);
            if (replacement == null) throw new IllegalStateException("No replacement API client available");
            EvosApiClient previous = currentApi;

            // Every old-generation operation is drained by the busy checks above,
            // and the claim lock prevents a new old-generation claim during swap.
            // Restart first: rejection leaves settings, API, timer, and accepting state intact.
            if (!poller.restart(reloaded.pollIntervalSeconds())) {
                retireApiAsync(replacement);
                return false;
            }
            settings = reloaded;
            currentApi = replacement;
            retireApiAsync(previous);
            return true;
        }
    }

    /**
     * Main-only close initiation. Service/runner close is invoked synchronously
     * on every call so repeated main close can retry deferred Skript cleanup.
     * Only asynchronous HTTP/state drains and off-main API close remain pending.
     */
    public CompletableFuture<Void> close() {
        requireMain();
        synchronized (claimLock) {
            if (closeFuture == null) closeFuture = new CompletableFuture<>();
            closed = true;

            CompletableFuture<Void> pollDrain = poller.close();
            CompletableFuture<Void> linkDrain = links.close();
            CompletableFuture<Void> runnerDrain = runner.close();
            CompletableFuture<Void> result = closeFuture;

            if (!closeInitialized) {
                closeInitialized = true;
                List<CompletableFuture<Void>> drains = new ArrayList<>();
                drains.add(pollDrain);
                drains.add(linkDrain);
                drains.add(runnerDrain);
                drains.addAll(retiredApiCloses);
                CompletableFuture<Void> allDrained = CompletableFuture.allOf(
                        drains.toArray(new CompletableFuture<?>[0]));
                allDrained.whenComplete((ignored, drainFailure) -> {
                    EvosApiClient api = currentApi;
                    CompletableFuture<Void> apiClose = executeAsync(api::close);
                    apiClose.whenComplete((closeIgnored, closeFailure) -> {
                        if (drainFailure != null) {
                            if (closeFailure != null) drainFailure.addSuppressed(closeFailure);
                            result.completeExceptionally(drainFailure);
                        } else if (closeFailure != null) {
                            result.completeExceptionally(closeFailure);
                        } else {
                            result.complete(null);
                        }
                    });
                });
            }
            return result;
        }
    }

    private void retireApiAsync(EvosApiClient api) {
        CompletableFuture<Void> closing = executeAsync(api::close);
        retiredApiCloses.add(closing);
        closing.whenComplete((ignored, failure) -> retiredApiCloses.remove(closing));
    }

    /**
     * Executes without ever running the callback on the main thread. Scheduler
     * rejection uses a daemon only when necessary; an inline off-main rejection
     * remains off-main. The returned future completes after the callback exits.
     */
    private CompletableFuture<Void> executeAsync(Runnable callback) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        AtomicBoolean claimed = new AtomicBoolean();
        Runnable once = () -> {
            if (!claimed.compareAndSet(false, true)) return;
            if (scheduler.isMainThread()) {
                Thread fallback = new Thread(() -> runAsyncCallback(callback, result),
                        "evoslabs-api-close");
                fallback.setDaemon(true);
                try {
                    fallback.start();
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
                return;
            }
            runAsyncCallback(callback, result);
        };
        try {
            scheduler.runAsync(once);
        } catch (RuntimeException rejection) {
            if (!scheduler.isMainThread()) {
                once.run();
            } else {
                Thread fallback = new Thread(once, "evoslabs-api-close");
                fallback.setDaemon(true);
                try {
                    fallback.start();
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            }
        }
        return result;
    }

    private static void runAsyncCallback(Runnable callback, CompletableFuture<Void> result) {
        try {
            callback.run();
            result.complete(null);
        } catch (Throwable failure) {
            result.completeExceptionally(failure);
        }
    }

    private void requireMain() {
        if (!scheduler.isMainThread()) {
            throw new IllegalStateException("Plugin lifecycle changes must begin on the main thread");
        }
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

    public PluginScheduler scheduler() {
        return scheduler;
    }

    public JobRunner runner() {
        return runner;
    }

    public SyncPoller poller() {
        return poller;
    }

    public LinkService links() {
        return links;
    }

    public EvosApiClient api() {
        return currentApi;
    }

    @FunctionalInterface
    public interface RunnerFactory {
        JobRunner create(
                PluginScheduler scheduler,
                Supplier<PluginSettings> settings,
                ServerTokenStore tokenStore,
                SyncStateStore stateStore,
                Supplier<EvosApiClient> api,
                Path backupRoot
        );
    }

    /** Serializes runner claims with the same lifecycle lock as poll/link claims. */
    private static final class SerializedRunner implements JobRunner {
        private final Object claimLock;
        private final JobRunner delegate;

        private SerializedRunner(Object claimLock, JobRunner delegate) {
            this.claimLock = claimLock;
            this.delegate = delegate;
        }

        @Override
        public boolean isRunning() {
            synchronized (claimLock) {
                return delegate.isRunning();
            }
        }

        @Override
        public RunResult run(String projectId, ApiTypes.JobRef job, String token) {
            synchronized (claimLock) {
                return delegate.run(projectId, job, token);
            }
        }

        @Override
        public CompletableFuture<Void> close() {
            synchronized (claimLock) {
                return delegate.close();
            }
        }
    }
}
