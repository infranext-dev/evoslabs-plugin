package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.EvosLabsPlugin;
import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.api.EvosApiClient;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.ServerFingerprint;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.util.PluginScheduler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The heartbeat and explicit sync-request owner. Fingerprints and all response
 * effects are main-confined; only HTTP runs asynchronously. Every accepted
 * stage is drained by {@link #close()} and fenced by {@link #stop()}.
 */
public final class SyncPoller {
    private final PluginScheduler scheduler;
    private final Supplier<PluginSettings> settings;
    private final ServerTokenStore tokenStore;
    private final Supplier<EvosApiClient> api;
    private final JobRunner runner;
    private final Supplier<ApiTypes.ServerInfo> fingerprint;
    private final Logger logger;
    private final Object claimLock;
    private final LongSupplier clock;

    private final Object lock = new Object();
    private final Set<Operation> operations = new HashSet<>();
    private final Set<MainStage> mainStages = new HashSet<>();

    /* Guarded by lock. */
    private boolean accepting;
    private boolean closed;
    private boolean pollInFlight;
    private long generation;
    private PluginScheduler.Handle task;
    private CompletableFuture<Void> closeFuture;

    private volatile long lastSeenAt;
    private volatile String projectId;
    private volatile ApiTypes.Manifest manifest;
    private volatile ApiTypes.ServerInfo info;
    /** Last info payload the backend acknowledged; null means send full info. */
    private volatile ApiTypes.ServerInfo lastSentInfo;
    private volatile String lastError;
    private long lastNetworkLog;

    public SyncPoller(
            EvosLabsPlugin plugin,
            PluginScheduler scheduler,
            Supplier<PluginSettings> settings,
            ServerTokenStore tokenStore,
            Supplier<EvosApiClient> api,
            JobRunner runner
    ) {
        this(scheduler, settings, tokenStore, api, runner,
                () -> ServerFingerprint.capture(settings.get().serverName(),
                        plugin.getPluginMeta().getVersion()),
                plugin.getLogger(), api, System::currentTimeMillis);
    }

    /** Pure injection seam; the claim lock is shared with PluginLifecycle. */
    public SyncPoller(
            PluginScheduler scheduler,
            Supplier<PluginSettings> settings,
            ServerTokenStore tokenStore,
            Supplier<EvosApiClient> api,
            JobRunner runner,
            Supplier<ApiTypes.ServerInfo> fingerprint,
            Logger logger,
            Object claimLock,
            LongSupplier clock
    ) {
        this.scheduler = scheduler;
        this.settings = settings;
        this.tokenStore = tokenStore;
        this.api = api;
        this.runner = runner;
        this.fingerprint = fingerprint;
        this.logger = logger;
        this.claimLock = claimLock;
        this.clock = clock;
    }

    public void start() {
        synchronized (claimLock) {
            synchronized (lock) {
                if (closed) return;
            }
            restartLocked(settings.get().pollIntervalSeconds());
        }
    }

    /**
     * Creates the replacement timer before canceling old state. The lifecycle
     * holds {@code claimLock} across this call and its settings/API swap.
     */
    public boolean restart(long pollIntervalSeconds) {
        synchronized (claimLock) {
            synchronized (lock) {
                if (closed) return false;
            }
            try {
                restartLocked(pollIntervalSeconds);
                return true;
            } catch (RuntimeException failure) {
                return false;
            }
        }
    }

    /** Caller holds {@code claimLock}; failed restart leaves the old generation intact. */
    private void restartLocked(long pollIntervalSeconds) {
        PluginScheduler.Handle previous;
        long replacementGeneration;
        synchronized (lock) {
            previous = task;
            replacementGeneration = generation + 1;
        }
        long periodMs = Math.max(2_000L, pollIntervalSeconds * 1_000L);
        TimerStage replacementStage = new TimerStage();
        PluginScheduler.Handle replacement = scheduler.runAsyncTimer(
                replacementStage, 1_000L, periodMs);
        if (previous != null) {
            try {
                previous.cancel();
            } catch (RuntimeException cancelFailure) {
                if (!previous.isCancelled()) {
                    try {
                        replacement.cancel();
                    } catch (RuntimeException rollbackFailure) {
                        cancelFailure.addSuppressed(rollbackFailure);
                    }
                    throw cancelFailure;
                }
                // A handle that canceled before throwing needs no rollback.
            }
        }
        synchronized (lock) {
            generation = replacementGeneration;
            task = replacement;
            accepting = true;
            replacementStage.accept();
        }
    }

    /** Fences current work and prevents new timer work, but does not drain it. */
    public void stop() {
        PluginScheduler.Handle previous;
        synchronized (claimLock) {
            synchronized (lock) {
                generation++;
                accepting = false;
                previous = task;
                task = null;
            }
        }
        if (previous != null) previous.cancel();
    }

    public boolean isBusy() {
        synchronized (lock) {
            return !operations.isEmpty();
        }
    }

    /**
     * Rejects new work and drains every accepted capture/HTTP/main stage.
     * Repeated calls return the same future. Main callers synchronously retire
     * queued main stages; off-main callers never execute main work inline.
     */
    public CompletableFuture<Void> close() {
        PluginScheduler.Handle previous;
        List<MainStage> drain;
        CompletableFuture<Void> future;
        synchronized (claimLock) {
            synchronized (lock) {
                if (closeFuture == null) {
                    closeFuture = new CompletableFuture<>();
                    generation++;
                }
                closed = true;
                accepting = false;
                previous = task;
                task = null;
                drain = new ArrayList<>(mainStages);
                future = closeFuture;
            }
        }
        if (previous != null) previous.cancel();
        if (scheduler.isMainThread()) {
            for (MainStage stage : drain) stage.run();
        }
        completeCloseIfDrained();
        return future;
    }

    /** Ask the backend to queue a job now (/evos sync). */
    public void requestSync(Consumer<String> reply) {
        Operation operation = acceptOperation(false);
        if (operation == null) return;
        MainStage capture = initialMainStage(operation, () -> {
            String token = tokenStore.read().orElse(null);
            if (token == null) {
                reply.accept("This server is not linked. Use /evos link <code>.");
                return;
            }
            AsyncStage http = nextAsyncStage(operation,
                    () -> executeRequestSync(operation, token, reply));
            if (http != null) submitAsync(http);
        });
        if (capture != null) submitInitialMain(capture);
    }

    private void executeRequestSync(
            Operation operation,
            String token,
            Consumer<String> reply
    ) {
        try {
            operation.client.requestSync(token);
            MainStage result = nextMainStage(operation,
                    () -> reply.accept("Sync queued. The plugin will pick it up on the next poll."));
            if (result != null) submitMain(result);
        } catch (ApiException exception) {
            MainStage result = nextMainStage(operation,
                    () -> reply.accept("Could not queue a sync: " + exception.getMessage()));
            if (result != null) submitMain(result);
        } catch (IOException exception) {
            MainStage result = nextMainStage(operation,
                    () -> reply.accept("Could not reach the EvosLabs API."));
            if (result != null) submitMain(result);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            MainStage result = nextMainStage(operation,
                    () -> reply.accept("Could not reach the EvosLabs API."));
            if (result != null) submitMain(result);
        }
    }

    private void tick() {
        Operation operation = acceptOperation(true);
        if (operation == null) return;
        MainStage capture = initialMainStage(operation, () -> captureAndPoll(operation));
        if (capture != null) submitInitialMain(capture);
    }

    /** Runs in a main stage. HTTP is a separately accepted asynchronous stage. */
    private void captureAndPoll(Operation operation) {
        String token = tokenStore.read().orElse(null);
        if (token == null) return;
        ApiTypes.ServerInfo captured;
        try {
            captured = fingerprint.get();
        } catch (Throwable throwable) {
            lastError = "Could not capture the server fingerprint.";
            logNetworkError(Level.WARNING, "Poll failed: " + throwable.getMessage());
            return;
        }
        // Heartbeats omit the whole info object when nothing changed; the
        // backend keeps its stored info. This keeps the 5s poll lean while
        // still resending full plugin lists after any change or a link.
        ApiTypes.ServerInfo payload = ServerFingerprint.sameInfo(lastSentInfo, captured)
                ? null : captured;
        AsyncStage http = nextAsyncStage(operation,
                () -> executePoll(operation, token, captured, payload));
        if (http != null) submitAsync(http);
    }

    private void executePoll(
            Operation operation,
            String token,
            ApiTypes.ServerInfo captured,
            ApiTypes.ServerInfo infoPayload
    ) {
        try {
            ApiTypes.PollResponse response = operation.client.poll(token, infoPayload);
            MainStage result = nextMainStage(operation,
                    () -> applyPollSuccess(token, captured, response));
            if (result != null) submitMain(result);
        } catch (ApiException exception) {
            MainStage result = nextMainStage(operation, () -> applyPollFailure(exception));
            if (result != null) submitMain(result);
        } catch (IOException exception) {
            MainStage result = nextMainStage(operation, () -> {
                lastError = "Could not reach the EvosLabs API.";
                logNetworkError(Level.WARNING, "Poll failed: " + exception.getMessage());
            });
            if (result != null) submitMain(result);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    /** Main-confined current-generation success, including while the runner is busy. */
    private void applyPollSuccess(
            String token,
            ApiTypes.ServerInfo captured,
            ApiTypes.PollResponse response
    ) {
        lastSeenAt = clock.getAsLong();
        projectId = response.projectId;
        manifest = response.manifest;
        info = captured;
        lastSentInfo = captured;
        lastError = null;
        if (response.job != null) {
            ApiTypes.JobRef job = response.job;
            String jobProject = response.projectId;
            // The lifecycle wrapper serializes this claim with reload/close.
            runner.run(jobProject, job, token);
        }
    }

    private void applyPollFailure(ApiException exception) {
        if (exception.isUnauthorized()) {
            tokenStore.clear();
            lastError = "The link was revoked. Run /evos link <code> with a new code.";
            logger.warning(lastError);
        } else if (exception.isRelinkRequired()) {
            tokenStore.clear();
            lastError = "The EvosLabs project no longer exists. Link this server again.";
            logger.warning(lastError);
        } else {
            lastError = exception.getMessage();
            logNetworkError(Level.WARNING, "Poll failed: " + exception.getMessage());
        }
    }

    private Operation acceptOperation(boolean poll) {
        synchronized (claimLock) {
            synchronized (lock) {
                if (closed || (poll && (!accepting || pollInFlight))) return null;
                EvosApiClient client = api.get();
                if (client == null) throw new IllegalStateException("No EvosLabs API client available");
                if (poll) pollInFlight = true;
                Operation operation = new Operation(generation, client, poll);
                operations.add(operation);
                return operation;
            }
        }
    }

    private MainStage initialMainStage(Operation operation, Runnable callback) {
        synchronized (lock) {
            if (!isCurrentLocked(operation)) {
                completeStage(operation);
                return null;
            }
            MainStage stage = new MainStage(operation, callback);
            mainStages.add(stage);
            return stage;
        }
    }

    private MainStage nextMainStage(Operation operation, Runnable callback) {
        synchronized (lock) {
            if (!isCurrentLocked(operation)) return null;
            operation.stages++;
            MainStage stage = new MainStage(operation, callback);
            mainStages.add(stage);
            return stage;
        }
    }

    private AsyncStage nextAsyncStage(Operation operation, Runnable callback) {
        synchronized (lock) {
            if (!isCurrentLocked(operation)) return null;
            operation.stages++;
            return new AsyncStage(operation, callback);
        }
    }

    private void submitInitialMain(MainStage stage) {
        if (scheduler.isMainThread()) stage.run();
        else submitMain(stage);
    }

    private void submitMain(MainStage stage) {
        try {
            scheduler.runOnMain(stage);
        } catch (RuntimeException rejection) {
            if (scheduler.isMainThread()) stage.run();
            else if (!scheduler.wasSubmitted(rejection)) stage.discard();
            // A submitted stage remains queued, tracked, and unclaimed for main execution.
        }
    }

    private void submitAsync(AsyncStage stage) {
        try {
            scheduler.runAsync(stage);
        } catch (RuntimeException rejection) {
            if (!scheduler.isMainThread()) {
                stage.run();
                return;
            }
            Thread fallback = new Thread(stage, "evoslabs-poller-http");
            fallback.setDaemon(true);
            try {
                fallback.start();
            } catch (Throwable failure) {
                stage.discard();
            }
        }
    }

    private boolean isCurrent(Operation operation) {
        synchronized (lock) {
            return isCurrentLocked(operation);
        }
    }

    private boolean isCurrentLocked(Operation operation) {
        return !closed && operation.generation == generation;
    }

    private void completeMainStage(MainStage stage) {
        synchronized (lock) {
            mainStages.remove(stage);
        }
        completeStage(stage.operation);
    }

    private void completeStage(Operation operation) {
        CompletableFuture<Void> complete = null;
        synchronized (lock) {
            if (operation.stages <= 0) return;
            operation.stages--;
            if (operation.stages == 0 && operations.remove(operation)) {
                if (operation.poll) pollInFlight = false;
                if (closed && operations.isEmpty()) complete = closeFuture;
            }
        }
        if (complete != null) complete.complete(null);
    }

    private void completeCloseIfDrained() {
        CompletableFuture<Void> complete = null;
        synchronized (lock) {
            if (closed && operations.isEmpty()) complete = closeFuture;
        }
        if (complete != null) complete.complete(null);
    }

    private void logNetworkError(Level level, String message) {
        long now = clock.getAsLong();
        if (now - lastNetworkLog < 60_000) return;
        lastNetworkLog = now;
        logger.log(level, message);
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
        lastSentInfo = null;
        lastError = null;
    }

    /** Inert until its restart commits, so a rolled-back timer cannot claim old-state work. */
    private final class TimerStage implements Runnable {
        private volatile boolean enabled;

        @Override
        public void run() {
            if (enabled) tick();
        }

        private void accept() {
            enabled = true;
        }
    }

    private static final class Operation {
        private final long generation;
        private final EvosApiClient client;
        private final boolean poll;
        private int stages = 1;

        private Operation(long generation, EvosApiClient client, boolean poll) {
            this.generation = generation;
            this.client = client;
            this.poll = poll;
        }
    }

    private final class MainStage implements Runnable {
        private final Operation operation;
        private final Runnable callback;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private MainStage(Operation operation, Runnable callback) {
            this.operation = operation;
            this.callback = callback;
        }

        @Override
        public void run() {
            if (!claimed.compareAndSet(false, true)) return;
            try {
                synchronized (claimLock) {
                    if (isCurrent(operation)) callback.run();
                }
            } finally {
                completeMainStage(this);
            }
        }

        private void discard() {
            if (claimed.compareAndSet(false, true)) completeMainStage(this);
        }
    }

    private final class AsyncStage implements Runnable {
        private final Operation operation;
        private final Runnable callback;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private AsyncStage(Operation operation, Runnable callback) {
            this.operation = operation;
            this.callback = callback;
        }

        @Override
        public void run() {
            if (!claimed.compareAndSet(false, true)) return;
            try {
                callback.run();
            } finally {
                completeStage(operation);
            }
        }

        private void discard() {
            if (claimed.compareAndSet(false, true)) completeStage(operation);
        }
    }
}
