package com.evoslabs.plugin.link;

import com.evoslabs.plugin.EvosLabsPlugin;
import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.api.EvosApiClient;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.sync.SyncPoller;
import com.evoslabs.plugin.util.PluginScheduler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Pair/unpair operations with main capture, async HTTP, and drained main effects. */
public final class LinkService {
    private final PluginScheduler scheduler;
    private final Supplier<EvosApiClient> api;
    private final ServerTokenStore tokens;
    private final SyncPoller poller;
    private final Supplier<ApiTypes.ServerInfo> fingerprint;
    private final Object claimLock;

    private final Object lock = new Object();
    private final Set<Operation> operations = new HashSet<>();
    private final Set<MainStage> mainStages = new HashSet<>();

    /* Guarded by lock. */
    private boolean closed;
    private long generation;
    private CompletableFuture<Void> closeFuture;

    public LinkService(
            EvosLabsPlugin plugin,
            PluginScheduler scheduler,
            Supplier<EvosApiClient> api,
            ServerTokenStore tokens,
            SyncPoller poller,
            Supplier<PluginSettings> settings
    ) {
        this(scheduler, api, tokens, poller, settings,
                () -> ServerFingerprint.capture(settings.get().serverName(),
                        plugin.getDescription().getVersion()), api);
    }

    /** Pure injection seam; the claim lock is shared with PluginLifecycle. */
    public LinkService(
            PluginScheduler scheduler,
            Supplier<EvosApiClient> api,
            ServerTokenStore tokens,
            SyncPoller poller,
            Supplier<PluginSettings> settings,
            Supplier<ApiTypes.ServerInfo> fingerprint,
            Object claimLock
    ) {
        this.scheduler = scheduler;
        this.api = api;
        this.tokens = tokens;
        this.poller = poller;
        this.fingerprint = fingerprint;
        this.claimLock = claimLock;
    }

    /**
     * Redeem a pairing code. Acceptance is busy immediately, including when
     * the required main fingerprint capture is still queued.
     */
    public void link(String code, Consumer<String> failure, Consumer<LinkResult> success) {
        Operation operation = acceptOperation();
        if (operation == null) return;
        MainStage capture = initialMainStage(operation, () -> {
            ApiTypes.ServerInfo info;
            String previousToken;
            try {
                info = fingerprint.get();
                previousToken = tokens.read().orElse(null);
            } catch (Throwable throwable) {
                failure.accept("Could not link: " + throwable.getMessage());
                return;
            }
            AsyncStage http = nextAsyncStage(operation,
                    () -> executeLink(operation, code, previousToken, info, failure, success));
            if (http != null) submitAsync(http);
        });
        if (capture != null) submitInitialMain(capture);
    }

    private void executeLink(
            Operation operation,
            String code,
            String previousToken,
            ApiTypes.ServerInfo info,
            Consumer<String> failure,
            Consumer<LinkResult> success
    ) {
        try {
            ApiTypes.LinkResponse response = operation.client.link(code, previousToken, info);
            MainStage result = nextMainStage(operation, () -> {
                try {
                    tokens.write(response.token);
                } catch (IOException exception) {
                    failure.accept("Could not reach the EvosLabs API. Check api.url and your connection.");
                    return;
                }
                poller.resetView();
                success.accept(new LinkResult(
                        response.project == null ? "project" : response.project.name,
                        response.warnings
                ));
            });
            if (result != null) submitMain(result);
        } catch (ApiException exception) {
            MainStage result = nextMainStage(operation,
                    () -> failure.accept("Could not link: " + exception.getMessage()));
            if (result != null) submitMain(result);
        } catch (IOException exception) {
            MainStage result = nextMainStage(operation, () -> failure.accept(
                    "Could not reach the EvosLabs API. Check api.url and your connection."));
            if (result != null) submitMain(result);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    /** Best-effort revoke, then forget the token locally if still current. */
    public void unlink(Consumer<String> reply) {
        Operation operation = acceptOperation();
        if (operation == null) return;
        MainStage capture = initialMainStage(operation, () -> {
            String token = tokens.read().orElse(null);
            if (token == null) {
                reply.accept("This server is not linked.");
                return;
            }
            AsyncStage http = nextAsyncStage(operation, () -> executeUnlink(operation, token, reply));
            if (http != null) submitAsync(http);
        });
        if (capture != null) submitInitialMain(capture);
    }

    private void executeUnlink(Operation operation, String token, Consumer<String> reply) {
        try {
            operation.client.unlink(token);
        } catch (Exception ignored) {
            // Offline or already revoked: the current local token still goes.
        }
        MainStage result = nextMainStage(operation, () -> {
            tokens.clear();
            poller.resetView();
            reply.accept("Server unlinked. Scripts already on disk are left in place.");
        });
        if (result != null) submitMain(result);
    }

    public boolean isBusy() {
        synchronized (lock) {
            return !operations.isEmpty();
        }
    }

    /** Rejects new link/unlink calls and drains all accepted stages. */
    public CompletableFuture<Void> close() {
        List<MainStage> drain;
        CompletableFuture<Void> future;
        synchronized (claimLock) {
            synchronized (lock) {
                if (closeFuture == null) {
                    closeFuture = new CompletableFuture<>();
                    generation++;
                }
                closed = true;
                drain = new ArrayList<>(mainStages);
                future = closeFuture;
            }
        }
        if (scheduler.isMainThread()) {
            for (MainStage stage : drain) stage.run();
        }
        completeCloseIfDrained();
        return future;
    }

    private Operation acceptOperation() {
        synchronized (claimLock) {
            synchronized (lock) {
                if (closed) return null;
                EvosApiClient client = api.get();
                if (client == null) throw new IllegalStateException("No EvosLabs API client available");
                Operation operation = new Operation(generation, client);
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
            Thread fallback = new Thread(stage, "evoslabs-link-http");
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
            if (operation.stages == 0 && operations.remove(operation)
                    && closed && operations.isEmpty()) {
                complete = closeFuture;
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

    private static final class Operation {
        private final long generation;
        private final EvosApiClient client;
        private int stages = 1;

        private Operation(long generation, EvosApiClient client) {
            this.generation = generation;
            this.client = client;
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

    public record LinkResult(String projectName, List<ApiTypes.Warning> warnings) {
    }
}
