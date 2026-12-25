package com.evoslabs.plugin.skript;

import com.evoslabs.plugin.util.PluginScheduler;
import ch.njol.skript.ScriptLoader;
import ch.njol.skript.ScriptLoader.ScriptInfo;
import ch.njol.skript.lang.parser.ParserInstance;
import ch.njol.skript.log.LogEntry;
import ch.njol.skript.log.LogHandler;
import ch.njol.skript.log.SkriptLogger;
import ch.njol.util.OpenCloseable;
import org.skriptlang.skript.lang.script.Script;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Uses Skript's `ScriptLoader` API to unload and load managed scripts directly
 * — the same calls `/sk reload <script>` uses — and a retaining log handler
 * collects the errors with their file and line.
 *
 * When the server enables asynchronous script loading, Skript parses on its
 * own threads and the thread-local handler cannot see those records; the
 * caller then merges in the console capture instead. The handle completes after
 * load termination and main-thread verification. With asynchronous loading
 * disabled, Skript itself may still load synchronously on the calling thread.
 */
final class ModernSkriptBridge implements SkriptBridge {

    private static final Logger LOGGER = Logger.getLogger(ModernSkriptBridge.class.getName());
    private static final long RETENTION_RETRY_DELAY_MS = 10L;
    private static final int MAX_RETENTION_RETRIES = 3;
    static final long RETENTION_WATCHDOG_DELAY_MS = 30_000L;

    private final SkriptContext context;
    private final Path managedRoot;
    private final PluginScheduler scheduler;
    private final SkriptAccess access;

    ModernSkriptBridge(SkriptContext context, Path managedRoot, PluginScheduler scheduler) {
        this(context, managedRoot, scheduler, new RealSkriptAccess());
    }

    ModernSkriptBridge(
            SkriptContext context,
            Path managedRoot,
            PluginScheduler scheduler,
            SkriptAccess access
    ) {
        this.context = context;
        this.managedRoot = managedRoot;
        this.scheduler = scheduler;
        this.access = access;
    }

    @Override
    public boolean available() {
        return context.available();
    }

    @Override
    public String version() {
        return context.version();
    }

    @Override
    public Path managedRoot() {
        return managedRoot;
    }

    @Override
    public Set<String> loadedManagedPaths(List<String> managedPaths) {
        Set<String> wanted = new LinkedHashSet<>(managedPaths);
        Set<String> loaded = new LinkedHashSet<>();
        Path root = managedRoot();
        if (root == null) return loaded;
        try {
            for (Script script : access.loadedScripts()) {
                String path = relativePath(scriptFile(script), root);
                if (path != null && wanted.contains(path)) loaded.add(path);
            }
        } catch (RuntimeException ignored) {
            // A script being unloaded concurrently cannot be listed safely;
            // the planner then reloads what it is unsure about.
        }
        return loaded;
    }

    @Override
    public ReloadHandle reload(ReloadRequest request) {
        if (!scheduler.isMainThread()) {
            throw new IllegalStateException("Skript reload must run on the server thread");
        }
        Path root = managedRoot();
        if (root == null) {
            return completedHandle(new ReloadReport(false, false, List.of(), Set.of(), true));
        }

        List<String> loadPaths = request.fullReload() ? request.allManaged() : request.changed();
        Set<String> unloadPaths = new LinkedHashSet<>(request.removed());
        unloadPaths.addAll(loadPaths);

        Set<Script> unload = new LinkedHashSet<>();
        for (String path : unloadPaths) {
            Script script = scriptFor(path);
            if (script != null) unload.add(script);
        }
        Set<File> files = new LinkedHashSet<>();
        for (String path : loadPaths) {
            File file = fileFor(path);
            if (file.isFile()) files.add(file);
        }

        LogCapture handler = access.startRetainingLog();
        // B5: only the real ManagedLogCapture takes Skript's OpenCloseable path.
        // Every other capture, including dual-interface fakes/proxies, is a legacy
        // main-managed compatibility case and receives OpenCloseable.EMPTY.
        OpenCloseable retentionCloseable = handler instanceof ManagedLogCapture
                ? (OpenCloseable) handler : OpenCloseable.EMPTY;
        ModernReloadHandle handle = new ModernReloadHandle(
                request, root, handler, new ArrayList<>(), !files.isEmpty());
        try {
            if (!unload.isEmpty()) {
                access.unloadScripts(unload);
                handle.reloaded = true;
            }
            if (!files.isEmpty()) {
                // Monitoring covers delegation itself and every throw-after-open path.
                // It is observational only; finish authority remains explicit below.
                handle.startManagedWatchdog();
                CompletableFuture<ScriptInfo> future =
                        access.loadScripts(files, retentionCloseable);
                future.whenComplete((ignored, failure) -> handle.onLoadTerminated(failure));
            } else {
                handle.onLoadTerminated(null);
            }
        } catch (Exception exception) {
            handle.onLoadTerminated(exception);
        }
        return handle;
    }

    private static ReloadHandle completedHandle(ReloadReport report) {
        CompletableFuture<ReloadReport> completion = CompletableFuture.completedFuture(report);
        return new ReloadHandle() {
            @Override
            public CompletableFuture<ReloadReport> completion() {
                return completion;
            }

            @Override
            public void cancel() {
                // No Skript work was started for this already-complete result.
            }
        };
    }

    /** Owns one load's verification and cleanup; Skript access stays on main. */
    final class ModernReloadHandle implements ReloadHandle {
        private enum FinishAuthority {
            VERIFICATION_DUE,
            CANCELLATION,
            MAIN_SHUTDOWN
        }

        private final CompletableFuture<ReloadReport> completion = new CompletableFuture<>();
        private final Object stateLock = new Object();
        private final AtomicBoolean cleanupStarted = new AtomicBoolean();
        private final AtomicBoolean retentionStopStarted = new AtomicBoolean();
        private final ReloadRequest request;
        private final Path root;
        private final LogCapture handler;
        private final List<Diagnostic> diagnostics;
        private final boolean loadAttempted;

        /* Guarded by stateLock. */
        private boolean loadTerminated;
        private boolean cancelled;
        private boolean cleanupScheduled;
        private FinishAuthority finishAuthority;
        private FinishAuthority pendingFinishAuthority;
        private PluginScheduler.Handle verificationHandle;
        private boolean verificationPending;
        private PluginScheduler.Handle retentionRetryHandle;
        private boolean retentionRetryPending;
        private int retentionRetries;
        private boolean severeLogEmitted;
        private PluginScheduler.Handle watchdogHandle;
        private boolean watchdogPending;
        private boolean watchdogRejectedInline;
        private boolean retentionRetryRejectedInline;
        private int watchdogSubmissionFailures;
        private RetentionEscalationState retentionState = RetentionEscalationState.MONITORING;
        private int escalationLogs;
        private int terminationCallbacks;
        private int verificationCallbacks;
        private int finishCallbacks;
        private int retryCallbacks;
        private int watchdogCallbacks;

        /* Volatile for rejection recording and the off-main shutdown fallback. */
        private volatile boolean loadEnded;
        private volatile boolean mainShutdown;
        private volatile boolean retentionStopped;
        private volatile Throwable terminationFailure;
        private volatile RuntimeException schedulingRejection;
        private volatile Throwable retentionFailure;

        /* Main-thread only. */
        private boolean reloaded;

        private ModernReloadHandle(
                ReloadRequest request,
                Path root,
                LogCapture handler,
                List<Diagnostic> diagnostics,
                boolean loadAttempted
        ) {
            this.request = request;
            this.root = root;
            this.handler = handler;
            this.diagnostics = diagnostics;
            this.loadAttempted = loadAttempted;
        }

        @Override
        public CompletableFuture<ReloadReport> completion() {
            return completion;
        }

        RetentionObservation observation() {
            synchronized (stateLock) {
                return new RetentionObservation(
                        terminationCallbacks,
                        verificationCallbacks,
                        finishCallbacks,
                        retryCallbacks,
                        watchdogCallbacks,
                        retentionRetries,
                        retentionState,
                        escalationLogs,
                        schedulingRejection != null
                );
            }
        }

        /** Caller holds stateLock. Main shutdown has highest authority, then cancellation. */
        private void grantFinishAuthorityLocked(FinishAuthority authority) {
            if (finishAuthority == null
                    || authority == FinishAuthority.MAIN_SHUTDOWN
                    || (authority == FinishAuthority.CANCELLATION
                            && finishAuthority == FinishAuthority.VERIFICATION_DUE)) {
                finishAuthority = authority;
            }
            if (pendingFinishAuthority != null) {
                pendingFinishAuthority = finishAuthority;
            }
        }

        private boolean hasPendingFinishAuthority() {
            synchronized (stateLock) {
                return pendingFinishAuthority != null;
            }
        }

        @Override
        public void cancel() {
            if (scheduler.isMainThread()) cancelOnMain();
            else cancelOffMain();
        }

        /** Cooperative timeout/cancellation: never stops Skript state off-main. */
        private void cancelOffMain() {
            PluginScheduler.Handle verification;
            boolean scheduleCleanup = false;
            synchronized (stateLock) {
                if (completion.isDone() || cleanupStarted.get()) return;
                // A rejected schedule clears cleanupScheduled, so a repeated
                // cancel can retry instead of being hidden by idempotence.
                if (cancelled && cleanupScheduled) return;
                cancelled = true;
                grantFinishAuthorityLocked(FinishAuthority.CANCELLATION);
                verification = verificationHandle;
                verificationHandle = null;
                if (loadEnded && !cleanupScheduled) {
                    cleanupScheduled = true;
                    scheduleCleanup = true;
                }
            }
            if (verification != null) verification.cancel();
            if (scheduleCleanup) scheduleMain(this::finishOnMain);
        }

        /** Main shutdown/close drains deferred work synchronously when possible. */
        private void cancelOnMain() {
            PluginScheduler.Handle verification;
            synchronized (stateLock) {
                if (completion.isDone()) return;
                cancelled = true;
                mainShutdown = true;
                grantFinishAuthorityLocked(FinishAuthority.MAIN_SHUTDOWN);
                cleanupScheduled = true;
                verification = verificationHandle;
                verificationHandle = null;
            }
            if (verification != null) verification.cancel();
            if (!loadEnded && !(handler instanceof ManagedLogCapture)) {
                try {
                    // Legacy retention must not leak while the close future waits for
                    // actual Skript work. Real managed retention is owned by Skript's
                    // supplier callback; main never stops it while the load is alive.
                    stopRetentionOnMain();
                } catch (Throwable failure) {
                    // stopRetentionOnMain records the failure for main cleanup.
                }
            }
            // Termination may have raced either the stop or its failure exit.
            // Recheck before allowing close to remain pending for live work.
            if (loadEnded) {
                onLoadTerminatedOnMain();
                // Also covers termination processed before this close.
                finishOnMain(FinishAuthority.MAIN_SHUTDOWN);
            }
        }

        /** Records actual termination on any thread before attempting main work. */
        private void onLoadTerminated(Throwable failure) {
            synchronized (stateLock) {
                if (loadEnded) return;
                terminationFailure = failure;
                loadEnded = true;
            }
            if (scheduler.isMainThread()) onLoadTerminatedOnMain();
            else scheduleMain(this::onLoadTerminatedOnMain);
        }

        /**
         * Ensures recorded termination has been applied on main before cleanup.
         * Returns false while the actual load is still alive or off-main.
         */
        private boolean ensureTerminationProcessedOnMain() {
            if (!scheduler.isMainThread()) return false;
            synchronized (stateLock) {
                if (!loadEnded) return false;
                if (!loadTerminated) {
                    loadTerminated = true;
                    applyTerminationOnMain();
                }
                return true;
            }
        }

        /** Caller holds stateLock and is on main; applies only recorded state. */
        private void applyTerminationOnMain() {
            Throwable failure = terminationFailure;
            if (failure != null) {
                diagnostics.add(new Diagnostic(null, null, "error",
                        "Skript reload failed: " + describe(failure)));
            } else if (loadAttempted) {
                reloaded = true;
            }
        }

        /** Processes recorded termination and owns all diagnostic/Skript access. */
        private void onLoadTerminatedOnMain() {
            if (!scheduler.isMainThread()) {
                scheduleMain(this::onLoadTerminatedOnMain);
                return;
            }
            boolean scheduleVerification = false;
            boolean scheduleCleanup = false;
            boolean finishDirect = false;
            synchronized (stateLock) {
                terminationCallbacks++;
                if (loadTerminated || completion.isDone()) return;
                loadTerminated = true;
                applyTerminationOnMain();
                if (mainShutdown) {
                    finishDirect = true;
                } else if (cancelled) {
                    if (!cleanupScheduled) {
                        cleanupScheduled = true;
                        scheduleCleanup = true;
                    }
                } else {
                    scheduleVerification = true;
                }
            }
            if (finishDirect) finishOnMain(FinishAuthority.MAIN_SHUTDOWN);
            if (scheduleCleanup) scheduleMain(this::finishOnMain);
            if (scheduleVerification) scheduleVerification();
        }

        /** Main rejection runs inline only when rejection happened before enqueue. */
        private void scheduleMain(Runnable task) {
            try {
                scheduler.runOnMain(task);
            } catch (RuntimeException rejection) {
                if (scheduler.wasSubmitted(rejection)) {
                    // Accepted callback remains queued and eligible exactly once.
                    return;
                }
                if (scheduler.isMainThread()) task.run();
                else onOffMainRejection(rejection);
            }
        }

        private void onOffMainRejection(RuntimeException rejection) {
            synchronized (stateLock) {
                schedulingRejection = rejection;
                cleanupScheduled = false;
            }
            completeExceptionallyAfterShutdownRejection();
        }

        /**
         * A main close may already have stopped retention. Only then, after
         * actual work ends, can rejection finish exceptionally off-main without
         * any further handler or Skript access.
         */
        private void completeExceptionallyAfterShutdownRejection() {
            // Managed retention never uses the off-main fallback: only confirmed
            // supplier-side quiescence published to main can authorize its cleanup.
            if (handler instanceof ManagedLogCapture) return;
            if (scheduler.isMainThread()
                    || !mainShutdown
                    || !loadEnded
                    || !retentionStopped
                    || !cleanupStarted.compareAndSet(false, true)) {
                return;
            }
            RuntimeException rejection = schedulingRejection;
            IllegalStateException failure = new IllegalStateException(
                    "Skript reload cleanup was rejected during shutdown", rejection);
            Throwable termination = terminationFailure;
            if (termination != null && termination != rejection) {
                failure.addSuppressed(termination);
            }
            completion.completeExceptionally(failure);
        }

        private void scheduleVerification() {
            synchronized (stateLock) {
                if (verificationPending || completion.isDone()) return;
                verificationPending = true;
            }
            PluginScheduler.Handle scheduled;
            try {
                scheduled = scheduler.runOnMainLater(
                        this::verificationDue, request.verifyWindowMs());
            } catch (RuntimeException rejection) {
                if (scheduler.wasSubmitted(rejection)) {
                    // Accepted verification remains queued; pending suppresses duplicates.
                    return;
                }
                synchronized (stateLock) {
                    verificationPending = false;
                }
                if (scheduler.isMainThread()) verificationDue();
                else onOffMainRejection(rejection);
                return;
            }
            PluginScheduler.Handle toCancel = null;
            boolean scheduleCleanup = false;
            synchronized (stateLock) {
                if (cancelled || completion.isDone()) {
                    verificationPending = false;
                    toCancel = scheduled;
                    if (!completion.isDone() && !cleanupScheduled) {
                        cleanupScheduled = true;
                        scheduleCleanup = true;
                    }
                } else {
                    verificationHandle = scheduled;
                }
            }
            // Cancellation may have raced the delay being assigned.
            if (toCancel != null) toCancel.cancel();
            if (scheduleCleanup) scheduleMain(this::finishOnMain);
        }

        private void verificationDue() {
            synchronized (stateLock) {
                verificationCallbacks++;
                verificationPending = false;
                verificationHandle = null;
                if (completion.isDone()) return;
                cleanupScheduled = true;
            }
            finishOnMain(FinishAuthority.VERIFICATION_DUE);
        }

        /** Only these three explicit sources may create finish authority. */
        private void finishOnMain(FinishAuthority authority) {
            synchronized (stateLock) {
                if (completion.isDone()) return;
                grantFinishAuthorityLocked(authority);
            }
            finishOnMain();
        }

        /** Retries and monitoring inherit authority; this method never creates it. */
        private void finishOnMain() {
            if (!scheduler.isMainThread()) {
                synchronized (stateLock) {
                    if (completion.isDone() || finishAuthority == null) return;
                }
                scheduleMain(this::finishOnMain);
                return;
            }
            synchronized (stateLock) {
                if (completion.isDone() || finishAuthority == null) return;
                finishCallbacks++;
            }
            // Cancellation can enqueue cleanup before the worker's termination
            // submission. Apply the recorded state here, on main, before report
            // construction; never complete while the actual load is alive.
            if (!ensureTerminationProcessedOnMain()) return;

            if (handler instanceof ManagedLogCapture) {
                ManagedLogCapture managed = (ManagedLogCapture) handler;
                ManagedLogCapture.CompletionArbitration arbitration =
                        managed.arbitrateCompletion(
                                completion::isDone,
                                () -> cleanupStarted.compareAndSet(false, true));
                if (arbitration.state()
                        == ManagedLogCapture.ArbitrationState.UNCONFIRMED) {
                    synchronized (stateLock) {
                        // Retry/watchdog may inherit this already-authorized pending finish,
                        // but neither path can create authority of its own.
                        pendingFinishAuthority = finishAuthority;
                    }
                    scheduleManagedRetentionRetry(arbitration.status());
                    scheduleManagedWatchdog();
                    return;
                }
                if (arbitration.state()
                        == ManagedLogCapture.ArbitrationState.ALREADY_ARBITRATED) {
                    return;
                }

                ManagedLogCapture.CompletionSnapshot snapshot = arbitration.snapshot();
                synchronized (stateLock) {
                    pendingFinishAuthority = null;
                }
                markRetentionRecovered(snapshot.status());
                try {
                    // Arbitration and seal are complete. Accepted stale callbacks may still
                    // run, but completion/CAS/seal checks make them no-ops.
                    clearRetentionRetry();
                    if (arbitration.failure() != null) {
                        completeArbitratedExceptionally(
                                arbitration.failure(), snapshot.status(), managed);
                        return;
                    }
                    if (!snapshot.status().failures().isEmpty()) {
                        completeArbitratedExceptionally(
                                snapshot.status().failures().get(0), snapshot.status(), managed);
                        return;
                    }

                    Collection<LogEntry> entries = snapshot.entries();
                    stopRetentionOnMain();
                    // First report side effect occurs only after arbitration and seal.
                    access.logAll(entries);
                    diagnostics.addAll(toSnapshotDiagnostics(snapshot.diagnostics(), root));

                    Set<String> loadedAfter = new LinkedHashSet<>();
                    for (String path : request.allManaged()) {
                        if (scriptFor(path) != null) loadedAfter.add(path);
                    }
                    ReloadReport report = new ReloadReport(
                            reloaded,
                            request.fullReload(),
                            dedupe(diagnostics),
                            loadedAfter,
                            !access.isAsync()
                    );
                    completion.complete(report);
                } catch (Throwable throwable) {
                    // Never reset cleanupStarted and never retry after seal/side effects.
                    completeArbitratedExceptionally(throwable, snapshot.status(), managed);
                }
                return;
            }

            if (!cleanupStarted.compareAndSet(false, true)) return;
            clearRetentionRetry();
            ReloadReport report;
            try {
                checkRetentionFailure();
                Collection<LogEntry> entries = new ArrayList<>(handler.getLog());
                stopRetentionOnMain();
                // Keep Skript's normal console output visible to server admins.
                access.logAll(entries);
                diagnostics.addAll(toDiagnostics(entries, root));

                Set<String> loadedAfter = new LinkedHashSet<>();
                for (String path : request.allManaged()) {
                    if (scriptFor(path) != null) loadedAfter.add(path);
                }
                report = new ReloadReport(
                        reloaded,
                        request.fullReload(),
                        dedupe(diagnostics),
                        loadedAfter,
                        !access.isAsync()
                );
            } catch (Throwable throwable) {
                try {
                    stopRetentionOnMain();
                } catch (Throwable stopFailure) {
                    throwable.addSuppressed(stopFailure);
                }
                completion.completeExceptionally(throwable);
                return;
            }
            completion.complete(report);
        }

        private void markRetentionRecovered(RetentionStatus status) {
            if (!status.quiescent()) return;
            synchronized (stateLock) {
                if (retentionState == RetentionEscalationState.BLOCKED
                        || retentionState == RetentionEscalationState.ESCALATED) {
                    retentionState = RetentionEscalationState.RECOVERED;
                }
            }
        }

        /** Caller already owns arbitration/seal; this method never retries or resets CAS. */
        private void completeArbitratedExceptionally(
                Throwable original,
                RetentionStatus status,
                ManagedLogCapture managed
        ) {
            Throwable failure = original != null
                    ? original : new IllegalStateException("Skript managed completion failed");
            if (status != null) {
                for (Throwable additional : status.failures()) {
                    addSuppressedDistinct(failure, additional);
                }
            }
            addSuppressedDistinct(failure, terminationFailure);
            addSuppressedDistinct(failure, schedulingRejection);
            addSuppressedDistinct(failure, retentionFailure);
            for (Throwable additional : managed.lateCallbackFailures()) {
                addSuppressedDistinct(failure, additional);
            }
            completion.completeExceptionally(failure);
        }

        private static void addSuppressedDistinct(Throwable original, Throwable additional) {
            if (additional == null || additional == original) return;
            for (Throwable existing : original.getSuppressed()) {
                if (existing == additional) return;
            }
            original.addSuppressed(additional);
        }

        /** Starts observational monitoring before managed load delegation. */
        private void startManagedWatchdog() {
            if (!(handler instanceof ManagedLogCapture) || !scheduler.isMainThread()) return;
            synchronized (stateLock) {
                if (completion.isDone() || cleanupStarted.get() || watchdogPending) return;
            }
            scheduleManagedWatchdog();
        }

        private void scheduleManagedWatchdog() {
            if (!(handler instanceof ManagedLogCapture) || !scheduler.isMainThread()) return;
            synchronized (stateLock) {
                if (completion.isDone() || cleanupStarted.get() || watchdogPending) return;
                watchdogPending = true;
            }

            PluginScheduler.Handle scheduled;
            try {
                scheduled = scheduler.runOnMainLater(
                        this::managedWatchdogDue, RETENTION_WATCHDOG_DELAY_MS);
            } catch (RuntimeException rejection) {
                boolean submitted = scheduler.wasSubmitted(rejection);
                boolean stopInline;
                synchronized (stateLock) {
                    watchdogHandle = null;
                    if (!submitted) {
                        watchdogPending = false;
                        watchdogSubmissionFailures++;
                        stopInline = watchdogSubmissionFailures >= MAX_RETENTION_RETRIES;
                    } else {
                        stopInline = false;
                    }
                }
                // Accepted callbacks stay queued. Before-enqueue rejection preserves the
                // main-inline contract but is bounded to avoid periodic inline recursion.
                if (submitted || stopInline) return;
                watchdogRejectedInline = true;
                managedWatchdogDue();
                return;
            }

            PluginScheduler.Handle toCancel = null;
            synchronized (stateLock) {
                watchdogSubmissionFailures = 0;
                if (completion.isDone() || cleanupStarted.get()) {
                    watchdogPending = false;
                    toCancel = scheduled;
                } else {
                    watchdogHandle = scheduled;
                }
            }
            if (toCancel != null) toCancel.cancel();
        }

        private void managedWatchdogDue() {
            ManagedLogCapture managed;
            boolean rejectedInline;
            synchronized (stateLock) {
                watchdogCallbacks++;
                watchdogHandle = null;
                watchdogPending = false;
                rejectedInline = watchdogRejectedInline;
                watchdogRejectedInline = false;
                if (completion.isDone() || cleanupStarted.get()) return;
                managed = (ManagedLogCapture) handler;
            }

            // One latest read drives every transition in this observation.
            RetentionStatus status = managed.retentionStatus();
            if (status.quiescent()) markRetentionRecovered(status);
            synchronized (stateLock) {
                if (completion.isDone() || cleanupStarted.get()) return;
            }

            if (status.quiescent() && hasPendingFinishAuthority()) {
                // Recovery may re-drive only an already-authorized pending finish.
                finishOnMain();
            } else if (!status.quiescent()) {
                // Observation/retry never creates finish authority from loadEnded or time.
                scheduleManagedRetentionRetry(status);
            }

            // Successor monitoring is independent of loadEnded, retry, and escalation.
            // Bounded inline rejection does not recursively create successors.
            if (!rejectedInline) scheduleManagedWatchdog();
        }

        /** Bounded main-scheduler escalation; never a terminal drain while UNKNOWN. */
        private void scheduleManagedRetentionRetry(RetentionStatus status) {
            if (!(handler instanceof ManagedLogCapture) || !scheduler.isMainThread()) return;
            boolean escalate = false;
            synchronized (stateLock) {
                if (completion.isDone() || cleanupStarted.get()) return;
                if (retentionState == RetentionEscalationState.MONITORING
                        || retentionState == RetentionEscalationState.RECOVERED) {
                    // A new active episode is visible even when the one-log latch is set.
                    retentionState = RetentionEscalationState.BLOCKED;
                }
                if (retentionRetryPending) return;
                if (retentionRetries >= MAX_RETENTION_RETRIES) {
                    if (severeLogEmitted) {
                        // Callers keep independent successor monitoring alive. A recovered/
                        // new episode remains BLOCKED and the one-log latch suppresses another.
                        return;
                    }
                    severeLogEmitted = true;
                    retentionState = RetentionEscalationState.ESCALATED;
                    escalationLogs++;
                    escalate = true;
                } else {
                    retentionRetries++;
                    retentionRetryPending = true;
                }
            }
            if (escalate) {
                Logger logger = LOGGER;
                if (context != null && context.plugin() != null) {
                    logger = context.plugin().getLogger();
                }
                logger.severe("EvosLabs Skript retention BLOCKED/UNKNOWN after "
                        + retentionRetries + " bounded main retries; reload completion remains "
                        + "pending: " + status.detail());
                return;
            }

            PluginScheduler.Handle scheduled;
            try {
                scheduled = scheduler.runOnMainLater(
                        this::managedRetentionRetryDue, RETENTION_RETRY_DELAY_MS);
            } catch (RuntimeException rejection) {
                boolean submitted = scheduler.wasSubmitted(rejection);
                synchronized (stateLock) {
                    retentionRetryHandle = null;
                    if (!submitted) retentionRetryPending = false;
                }
                // A queue-then-throw callback remains eligible and must not run inline.
                if (submitted) return;
                retentionRetryRejectedInline = true;
                managedRetentionRetryDue();
                return;
            }

            PluginScheduler.Handle toCancel = null;
            synchronized (stateLock) {
                if (completion.isDone() || cleanupStarted.get()) {
                    retentionRetryPending = false;
                    toCancel = scheduled;
                } else {
                    retentionRetryHandle = scheduled;
                }
            }
            if (toCancel != null) toCancel.cancel();
        }

        private void managedRetentionRetryDue() {
            ManagedLogCapture managed;
            boolean rejectedInline;
            synchronized (stateLock) {
                retryCallbacks++;
                retentionRetryHandle = null;
                retentionRetryPending = false;
                rejectedInline = retentionRetryRejectedInline;
                retentionRetryRejectedInline = false;
                if (completion.isDone() || cleanupStarted.get()) return;
                managed = (ManagedLogCapture) handler;
            }

            // One latest read; no loadEnded-only finish and no stale second observation.
            RetentionStatus status = managed.retentionStatus();
            if (status.quiescent()) markRetentionRecovered(status);
            synchronized (stateLock) {
                if (completion.isDone() || cleanupStarted.get()) return;
            }
            if (status.quiescent() && hasPendingFinishAuthority()) {
                finishOnMain();
            } else if (!status.quiescent()) {
                scheduleManagedRetentionRetry(status);
            }
            if (!rejectedInline) scheduleManagedWatchdog();
        }

        private void clearRetentionRetry() {
            PluginScheduler.Handle retry;
            PluginScheduler.Handle watchdog;
            synchronized (stateLock) {
                retry = retentionRetryHandle;
                retentionRetryHandle = null;
                retentionRetryPending = false;
                watchdog = watchdogHandle;
                watchdogHandle = null;
                watchdogPending = false;
            }
            if (retry != null) retry.cancel();
            if (watchdog != null) watchdog.cancel();
        }

        private void checkRetentionFailure() {
            if (retentionFailure != null) {
                throw new IllegalStateException("Retention stop previously failed", retentionFailure);
            }
        }

        /** The only retention-stop path; it is never called off-main. */
        private void stopRetentionOnMain() throws Throwable {
            if (!scheduler.isMainThread()) {
                throw new IllegalStateException("Retention stop must run on main");
            }
            checkRetentionFailure();
            if (handler instanceof ManagedLogCapture) {
                ManagedLogCapture managed = (ManagedLogCapture) handler;
                RetentionStatus status = managed.retentionStatus();
                if (!status.quiescent()) {
                    throw new IllegalStateException(
                            "Managed retention quiescence is not confirmed: " + status.detail());
                }
                // Skript owns the real managed open/close callbacks. Main never calls
                // stop(), never inspects another thread's ThreadLocal, and does not use
                // retentionStopped as evidence for the managed path.
                return;
            }
            // LogCapture-only and non-real dual-interface fakes/proxies are legacy
            // main-managed compatibility cases, even when they implement OpenCloseable.
            if (retentionStopStarted.compareAndSet(false, true)) {
                try {
                    handler.stop();
                    retentionStopped = true;
                } catch (Throwable failure) {
                    retentionFailure = failure;
                    throw failure;
                }
            }
        }
    }

    private List<Diagnostic> toDiagnostics(Collection<LogEntry> entries, Path root) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        for (LogEntry entry : entries) {
            if (entry.getLevel().intValue() < Level.WARNING.intValue()) continue;
            String severity = entry.getLevel().intValue() >= Level.SEVERE.intValue()
                    ? "error"
                    : "warning";
            String path = null;
            Integer line = null;
            try {
                if (entry.node != null) {
                    line = entry.node.getLine();
                    if (entry.node.getConfig() != null && entry.node.getConfig().getFile() != null) {
                        Path source = entry.node.getConfig().getFile().toPath().toAbsolutePath().normalize();
                        if (source.startsWith(root)) {
                            path = root.relativize(source).toString().replace('\\', '/');
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // A log entry without a location is still worth reporting.
            }
            diagnostics.add(new Diagnostic(path, line, severity, entry.getMessage()));
        }
        return diagnostics;
    }

    private List<Diagnostic> toSnapshotDiagnostics(List<DiagnosticEntry> entries, Path root) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        for (DiagnosticEntry entry : entries) {
            if (entry.level() < Level.WARNING.intValue()) continue;
            String severity = entry.level() >= Level.SEVERE.intValue() ? "error" : "warning";
            String path = null;
            Path source = entry.source();
            if (source != null && source.startsWith(root)) {
                path = root.relativize(source).toString().replace('\\', '/');
            }
            diagnostics.add(new Diagnostic(path, entry.line(), severity, entry.message()));
        }
        return diagnostics;
    }

    private List<Diagnostic> dedupe(List<Diagnostic> diagnostics) {
        Set<String> seen = new LinkedHashSet<>();
        List<Diagnostic> out = new ArrayList<>();
        for (Diagnostic diagnostic : diagnostics) {
            String key = diagnostic.severity() + "|" + diagnostic.path() + "|"
                    + diagnostic.line() + "|" + diagnostic.message();
            if (seen.add(key)) out.add(diagnostic);
        }
        return out;
    }

    /**
     * The loaded script for a project path.
     *
     * This must not require the file to still exist: a deleted workspace file
     * is unloaded in the same job, after the file has already been removed, so
     * loading this from disk would leave the old script running in Skript.
     * `getLoadedScripts()` is Skript's in-memory list.
     */
    private Script scriptFor(String projectPath) {
        Path root = managedRoot();
        if (root == null) return null;
        try {
            for (Script script : access.loadedScripts()) {
                if (projectPath.equals(relativePath(scriptFile(script), root))) return script;
            }
        } catch (RuntimeException ignored) {
            // Fall through: the caller reports the path as not loaded.
        }
        return null;
    }

    /** The file a loaded script came from, or null when Skript has no path. */
    private Path scriptFile(Script script) {
        try {
            if (script.getConfig() == null || script.getConfig().getFile() == null) return null;
            return script.getConfig().getFile().toPath().toAbsolutePath().normalize();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** A project-relative, slash-separated path, or null when `file` is outside. */
    private String relativePath(Path file, Path root) {
        if (file == null) return null;
        return SkriptPaths.relative(root, file);
    }

    private File fileFor(String projectPath) {
        Path root = managedRoot();
        if (root == null) return new File(projectPath);
        return root.resolve(projectPath).toFile();
    }

    private String describe(Throwable throwable) {
        Throwable cause = throwable.getCause() != null ? throwable.getCause() : throwable;
        return cause.getClass().getSimpleName()
                + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
    }

    /** Internal boundary that keeps deterministic tests off static Skript state. */
    interface LogCapture {
        Collection<LogEntry> getLog();

        void stop();
    }

    interface SkriptAccess {
        Set<Script> loadedScripts();

        ScriptInfo unloadScripts(Set<Script> scripts);

        CompletableFuture<ScriptInfo> loadScripts(Set<File> files, OpenCloseable closeable);

        boolean isAsync();

        LogCapture startRetainingLog();

        void logAll(Collection<LogEntry> entries);
    }

    /** Diagnostic fields captured when an entry is published, not when main reads it. */
    static final class DiagnosticEntry {
        private final int level;
        private final String message;
        private final Integer line;
        private final Path source;

        private DiagnosticEntry(int level, String message, Integer line, Path source) {
            this.level = level;
            this.message = message;
            this.line = line;
            this.source = source;
        }

        private static DiagnosticEntry from(LogEntry entry) {
            Integer line = null;
            Path source = null;
            try {
                if (entry.node != null) {
                    line = entry.node.getLine();
                    if (entry.node.getConfig() != null && entry.node.getConfig().getFile() != null) {
                        source = entry.node.getConfig().getFile().toPath()
                                .toAbsolutePath().normalize();
                    }
                }
            } catch (RuntimeException ignored) {
                // Preserve the message and severity even when no location is available.
            }
            return new DiagnosticEntry(
                    entry.getLevel().intValue(), entry.getMessage(), line, source);
        }

        private int level() {
            return level;
        }

        private String message() {
            return message;
        }

        private Integer line() {
            return line;
        }

        private Path source() {
            return source;
        }
    }

    /**
     * Purpose-built retention with one private lock and one immutable volatile snapshot.
     * It deliberately has no RetainingLogHandler deque/print/backup/restore API.
     */
    static class ConcurrentRetainingLogHandler extends LogHandler {
        private final Object lock = new Object();
        private volatile Snapshot snapshot = new Snapshot(List.of(), List.of(), 0);

        @Override
        public LogHandler.LogResult log(LogEntry entry) {
            Objects.requireNonNull(entry, "entry");
            DiagnosticEntry diagnostic = DiagnosticEntry.from(entry);
            synchronized (lock) {
                Snapshot previous = snapshot;
                List<LogEntry> entries = new ArrayList<>(previous.entries.size() + 1);
                entries.addAll(previous.entries);
                entries.add(entry);
                List<DiagnosticEntry> diagnostics =
                        new ArrayList<>(previous.diagnostics.size() + 1);
                diagnostics.addAll(previous.diagnostics);
                diagnostics.add(diagnostic);
                int errors = previous.errors
                        + (entry.getLevel().intValue() >= Level.SEVERE.intValue() ? 1 : 0);
                snapshot = new Snapshot(
                        List.copyOf(entries), List.copyOf(diagnostics), errors);
            }
            return LogHandler.LogResult.CACHED;
        }

        public Collection<LogEntry> getLog() {
            return new ArrayList<>(snapshot.entries);
        }

        public int getNumErrors() {
            return snapshot.errors;
        }

        /** One locked, compound read for completion; getLog() remains an independent copy. */
        private Snapshot completionSnapshot() {
            synchronized (lock) {
                Snapshot current = snapshot;
                return new Snapshot(
                        List.copyOf(getLog()), current.diagnostics, current.errors);
            }
        }

        private static final class Snapshot {
            private final List<LogEntry> entries;
            private final List<DiagnosticEntry> diagnostics;
            private final int errors;

            private Snapshot(List<LogEntry> entries, List<DiagnosticEntry> diagnostics, int errors) {
                this.entries = entries;
                this.diagnostics = diagnostics;
                this.errors = errors;
            }
        }
    }

    enum RetentionEscalationState {
        MONITORING,
        BLOCKED,
        ESCALATED,
        RECOVERED
    }

    /** Package-private deterministic observation required by the core-2 ruling. */
    record RetentionObservation(
            int terminationCallbacks,
            int verificationCallbacks,
            int finishCallbacks,
            int retryCallbacks,
            int watchdogCallbacks,
            int retentionRetries,
            RetentionEscalationState state,
            int escalationLogs,
            boolean rejectionRecorded
    ) {
    }

    enum RegistrationState {
        CONFIRMED_REGISTERED,
        CONFIRMED_EMPTY,
        UNKNOWN
    }

    /** Immutable main-facing view; no ThreadLocal is inspected to create this view. */
    static final class RetentionStatus {
        private final boolean quiescent;
        private final RegistrationState state;
        private final List<Throwable> failures;
        private final String detail;

        private RetentionStatus(
                boolean quiescent,
                RegistrationState state,
                List<Throwable> failures,
                String detail
        ) {
            this.quiescent = quiescent;
            this.state = state;
            this.failures = List.copyOf(failures);
            this.detail = detail;
        }

        boolean quiescent() {
            return quiescent;
        }

        RegistrationState state() {
            return state;
        }

        List<Throwable> failures() {
            return failures;
        }

        String detail() {
            return detail;
        }
    }

    /**
     * Real production-managed retention. Open/close attempts and same-thread identity
     * inspections are published under one lock before this wrapper returns or throws.
     */
    static class ManagedLogCapture implements LogCapture, OpenCloseable {
        private final ConcurrentRetainingLogHandler handler;
        private final Object stateLock = new Object();
        private final Map<Thread, ThreadRetention> threads = new HashMap<>();
        private final List<Throwable> failures = new ArrayList<>();
        private long nextGeneration;
        private volatile RetentionStatus status;
        private boolean sealed;
        private volatile List<Throwable> lateCallbackFailures = List.of();

        ManagedLogCapture() {
            this(new ConcurrentRetainingLogHandler());
        }

        ManagedLogCapture(ConcurrentRetainingLogHandler handler) {
            this.handler = Objects.requireNonNull(handler, "handler");
            this.status = computeStatusLocked();
        }

        RetentionStatus retentionStatus() {
            return status;
        }

        boolean isSealed() {
            synchronized (stateLock) {
                return sealed;
            }
        }

        List<Throwable> lateCallbackFailures() {
            return lateCallbackFailures;
        }

        /**
         * Atomically checks completion/quiescence, arbitrates cleanupStarted, and seals
         * callback publication under the same lock used by open/close. UNCONFIRMED does
         * not consume the arbitration supplier and remains retryable.
         */
        private CompletionArbitration arbitrateCompletion(
                BooleanSupplier completionDone,
                BooleanSupplier cleanupArbitration
        ) {
            synchronized (stateLock) {
                if (completionDone.getAsBoolean() || sealed) {
                    return CompletionArbitration.alreadyArbitrated();
                }
                publishLocked();
                if (!status.quiescent()) {
                    return CompletionArbitration.unconfirmed(status);
                }
                if (completionDone.getAsBoolean() || sealed) {
                    return CompletionArbitration.alreadyArbitrated();
                }
                if (!cleanupArbitration.getAsBoolean()) {
                    return CompletionArbitration.alreadyArbitrated();
                }

                sealed = true;
                if (!status.failures().isEmpty()) {
                    return CompletionArbitration.sealed(
                            new CompletionSnapshot(status, List.of(), List.of()), null);
                }
                try {
                    ConcurrentRetainingLogHandler.Snapshot retained = handler.completionSnapshot();
                    return CompletionArbitration.sealed(
                            new CompletionSnapshot(
                                    status,
                                    List.copyOf(retained.entries),
                                    List.copyOf(retained.diagnostics)),
                            null);
                } catch (Throwable failure) {
                    return CompletionArbitration.sealed(
                            new CompletionSnapshot(status, List.of(), List.of()), failure);
                }
            }
        }

        private IllegalStateException lateCallbackLocked(String callback) {
            IllegalStateException failure = new IllegalStateException(
                    "Managed " + callback + " refused after terminal completion seal");
            List<Throwable> updated = new ArrayList<>(lateCallbackFailures);
            updated.add(failure);
            lateCallbackFailures = List.copyOf(updated);
            return failure;
        }

        @Override
        public Collection<LogEntry> getLog() {
            synchronized (stateLock) {
                publishLocked();
                if (!status.quiescent()) {
                    throw new IllegalStateException(
                            "Managed retention quiescence is not confirmed: " + status.detail());
                }
                return handler.getLog();
            }
        }

        @Override
        public void stop() {
            // Main-facing stop is intentionally a no-op for real managed retention.
        }

        @Override
        public void open() {
            Thread current = Thread.currentThread();
            synchronized (stateLock) {
                if (sealed) throw lateCallbackLocked("open");
                ThreadRetention thread = threadLocked(current);
                Generation generation = new Generation(++nextGeneration, thread);
                thread.generations.add(generation);
                // Publish the attempt before any delegation can register the handler.
                publishLocked();

                Inspection before;
                try {
                    before = inspectLocked(thread);
                } catch (Throwable inspection) {
                    if (thread.directZero && !generation.delegateOpenAttempted) {
                        // No delegation occurred, so the earlier zero still proves this new
                        // generation and all relevant generations on this thread empty. Record
                        // both causes; computeStatusLocked still honors every actual UNKNOWN.
                        recordInspectionFailureLocked(thread, inspection);
                        IllegalStateException protocol = protocolLocked(
                                "Managed open inspection failed before delegate open was attempted");
                        generation.openFailure = combine(inspection, protocol);
                        proveDirectZeroLocked(thread);
                        publishLocked();
                        throw propagate(generation.openFailure);
                    }
                    generation.openResolved = true;
                    generation.registration = RegistrationState.UNKNOWN;
                    generation.openFailure = inspection;
                    recordInspectionFailureLocked(thread, inspection);
                    publishLocked();
                    throw propagate(inspection);
                }
                generation.beforeOpenCount = before.count;

                // Delegation, not generation creation, is the point where registration becomes
                // possible. Invalidate older zero only now and record the attempt per generation.
                generation.delegateOpenAttempted = true;
                thread.directZero = false;
                Throwable delegated = null;
                try {
                    handler.open();
                } catch (Throwable throwable) {
                    delegated = throwable;
                    generation.openFailure = throwable;
                    recordFailureLocked(throwable);
                }

                Inspection after;
                try {
                    after = inspectAndProveZeroLocked(thread);
                } catch (Throwable inspection) {
                    generation.openResolved = true;
                    generation.registration = RegistrationState.UNKNOWN;
                    generation.openFailure = combine(delegated, inspection);
                    recordInspectionFailureLocked(thread, inspection);
                    publishLocked();
                    throw propagate(generation.openFailure);
                }
                generation.afterOpenCount = after.count;
                if (after.count == 0) {
                    // Direct zero is quiescent for every generation on this thread. Preserve
                    // the open/protocol failure for exceptional, never normal, completion.
                    generation.registration = RegistrationState.CONFIRMED_EMPTY;
                    if (before.count == 0) {
                        if (delegated == null) {
                            delegated = protocolLocked(
                                    "Managed open returned without registering its handler");
                            generation.openFailure = delegated;
                        }
                    } else {
                        IllegalStateException mismatch = protocolLocked(
                                "Managed open identity count changed unexpectedly: before="
                                        + before.count + " after=" + after.count);
                        delegated = combine(delegated, mismatch);
                        generation.openFailure = delegated;
                    }
                } else if (after.count == before.count + 1) {
                    generation.registration = RegistrationState.CONFIRMED_REGISTERED;
                } else if (after.count == before.count) {
                    generation.registration = RegistrationState.CONFIRMED_EMPTY;
                    if (delegated == null) {
                        delegated = protocolLocked(
                                "Managed open returned without registering its handler");
                        generation.openFailure = delegated;
                    }
                } else {
                    generation.registration = RegistrationState.UNKNOWN;
                    thread.inspectionUnknown = true;
                    IllegalStateException mismatch = protocolLocked(
                            "Managed open identity count changed unexpectedly: before="
                                    + before.count + " after=" + after.count);
                    delegated = combine(delegated, mismatch);
                    generation.openFailure = delegated;
                }
                generation.openResolved = true;
                publishLocked();

                if (delegated != null
                        && generation.registration == RegistrationState.CONFIRMED_REGISTERED) {
                    // Skript may not call close after open throws. Make exactly one
                    // immediate same-thread cleanup attempt under the normal order checks.
                    try {
                        closeLocked(thread, generation, false);
                    } catch (Throwable cleanup) {
                        if (cleanup != delegated) delegated.addSuppressed(cleanup);
                    }
                    publishLocked();
                }
                if (delegated != null) throw propagate(delegated);
            }
        }

        @Override
        public void close() {
            Thread current = Thread.currentThread();
            synchronized (stateLock) {
                if (sealed) throw lateCallbackLocked("close");
                ThreadRetention thread = threads.get(current);
                Generation generation = thread == null
                        ? null : latestOpenGenerationLocked(thread);
                closeLocked(thread, generation, true);
            }
        }

        /**
         * Caller holds stateLock. retryAllowed is false only for the single immediate
         * cleanup after open failure. Delegate attempts are cumulative per generation.
         */
        private void closeLocked(
                ThreadRetention thread,
                Generation generation,
                boolean retryAllowed
        ) {
            Thread current = Thread.currentThread();
            if (generation == null) {
                IllegalStateException failure = protocolLocked(
                        "Wrong-thread or duplicate managed close without a matching open");
                ThreadRetention inspected = thread != null ? thread : threadLocked(current);
                try {
                    inspectAndProveZeroLocked(inspected);
                } catch (Throwable inspection) {
                    recordInspectionFailureLocked(inspected, inspection);
                    failure.addSuppressed(inspection);
                }
                publishLocked();
                throw failure;
            }
            if (thread == null || thread.owner != current) {
                throw new IllegalStateException("Cross-thread managed close refused");
            }
            if (!generation.openResolved) {
                generation.closeAttempted = true;
                generation.closeResolved = true;
                generation.closeRegistration = RegistrationState.UNKNOWN;
                IllegalStateException failure = protocolLocked(
                        "Managed close arrived before its open attempt resolved");
                try {
                    inspectAndProveZeroLocked(thread);
                } catch (Throwable inspection) {
                    recordInspectionFailureLocked(thread, inspection);
                    failure.addSuppressed(inspection);
                }
                publishLocked();
                throw failure;
            }

            while (true) {
                Inspection before;
                try {
                    before = inspectLocked(thread);
                } catch (Throwable inspection) {
                    generation.closeAttempted = true;
                    generation.closeResolved = false;
                    generation.closeRegistration = RegistrationState.UNKNOWN;
                    recordInspectionFailureLocked(thread, inspection);
                    publishLocked();
                    throw propagate(inspection);
                }
                generation.closeAttempted = true;
                generation.beforeCloseCount = before.count;

                if (before.count == 0) {
                    // One successful zero read is sticky and resolves all generations on this
                    // thread. Never erase it with a redundant second inspection.
                    boolean expectedEmpty =
                            generation.registration == RegistrationState.CONFIRMED_EMPTY;
                    proveDirectZeroLocked(thread);
                    if (expectedEmpty) {
                        generation.closeReturned = true;
                        publishLocked();
                        return;
                    }
                    IllegalStateException failure = protocolLocked(
                            "Managed close proved zero identities after a failed/open registration");
                    publishLocked();
                    throw failure;
                }

                if (generation.registration == RegistrationState.UNKNOWN
                        && before.headIsHandler) {
                    // Later successful inspection recovers the actual registration.
                    generation.registration = RegistrationState.CONFIRMED_REGISTERED;
                    publishLocked();
                }
                if (generation.registration == RegistrationState.CONFIRMED_EMPTY) {
                    generation.closeResolved = true;
                    generation.closeRegistration = RegistrationState.UNKNOWN;
                    IllegalStateException failure = protocolLocked(
                            "Managed registration reappeared after confirmed-empty open");
                    publishLocked();
                    throw failure;
                }
                if (generation.registration == RegistrationState.UNKNOWN) {
                    generation.closeRegistration = RegistrationState.UNKNOWN;
                    generation.closeRefused = true;
                    IllegalStateException failure = protocolLocked(
                            "Managed close registration remains unconfirmed");
                    try {
                        inspectAndProveZeroLocked(thread);
                    } catch (Throwable inspection) {
                        recordInspectionFailureLocked(thread, inspection);
                        failure.addSuppressed(inspection);
                    }
                    publishLocked();
                    throw failure;
                }
                if (!before.headIsHandler) {
                    generation.closeRegistration = RegistrationState.CONFIRMED_REGISTERED;
                    generation.closeRefused = true;
                    // No delegate attempt is consumed; a later ordered invocation may recover.
                    IllegalStateException refusal = protocolLocked(
                            "Out-of-order managed close refused: unrelated handler is at head");
                    try {
                        inspectAndProveZeroLocked(thread);
                    } catch (Throwable inspection) {
                        generation.closeResolved = true;
                        generation.closeRegistration = RegistrationState.UNKNOWN;
                        recordInspectionFailureLocked(thread, inspection);
                        refusal.addSuppressed(inspection);
                    }
                    publishLocked();
                    throw refusal;
                }
                if (generation.closeAttempts >= 2) {
                    generation.closeResolved = true;
                    generation.closeRegistration = RegistrationState.CONFIRMED_REGISTERED;
                    IllegalStateException failure = protocolLocked(
                            "Cumulative managed close delegate-attempt bound exhausted");
                    publishLocked();
                    throw failure;
                }

                Throwable delegated = null;
                generation.closeAttempts++;
                try {
                    handler.close();
                } catch (Throwable throwable) {
                    delegated = throwable;
                    if (generation.closeFailure == null) generation.closeFailure = throwable;
                    recordFailureLocked(throwable);
                }

                Inspection after;
                try {
                    after = inspectAndProveZeroLocked(thread);
                } catch (Throwable inspection) {
                    generation.closeResolved = false;
                    generation.closeRegistration = RegistrationState.UNKNOWN;
                    Throwable outcome = combine(delegated, inspection);
                    recordInspectionFailureLocked(thread, inspection);
                    publishLocked();
                    throw propagate(outcome);
                }
                generation.afterCloseCount = after.count;
                if (after.count == before.count - 1) {
                    generation.closeResolved = true;
                    generation.closeRegistration = RegistrationState.CONFIRMED_EMPTY;
                    generation.closeReturned = delegated == null;
                    publishLocked();
                    if (delegated != null) throw propagate(delegated);
                    if (generation.closeFailure != null) {
                        throw propagate(generation.closeFailure);
                    }
                    return;
                }
                if (after.count == before.count && delegated != null) {
                    generation.closeRegistration = RegistrationState.CONFIRMED_REGISTERED;
                    generation.closeResolved = false;
                    publishLocked();
                    if (retryAllowed && generation.closeAttempts < 2) {
                        // Reinspect order before the one permitted automatic retry.
                        continue;
                    }
                    if (generation.closeAttempts >= 2) {
                        generation.closeResolved = true;
                        IllegalStateException bound = protocolLocked(
                                "Cumulative managed close delegate-attempt bound exhausted");
                        publishLocked();
                        throw propagate(combine(delegated, bound));
                    }
                    // The single open-failure cleanup attempt failed. Leave the generation
                    // open so a later invocation can use only the remaining attempt.
                    throw propagate(delegated);
                }

                generation.closeResolved = true;
                generation.closeRegistration = after.count > 0
                        ? RegistrationState.CONFIRMED_REGISTERED
                        : RegistrationState.CONFIRMED_EMPTY;
                IllegalStateException failure = protocolLocked(
                        "Managed close did not confirm exactly one identity pop: before="
                                + before.count + " after=" + after.count
                                + " delegateAttempts=" + generation.closeAttempts);
                Throwable outcome = combine(delegated, failure);
                publishLocked();
                throw propagate(outcome);
            }
        }

        private ThreadRetention threadLocked(Thread thread) {
            return threads.computeIfAbsent(thread, ThreadRetention::new);
        }

        private Generation latestOpenGenerationLocked(ThreadRetention thread) {
            for (int i = thread.generations.size() - 1; i >= 0; i--) {
                Generation generation = thread.generations.get(i);
                if (!generation.closeResolved) return generation;
            }
            return null;
        }

        /** Same-thread only; calling this for another thread is a protocol violation. */
        private Inspection inspectLocked(ThreadRetention thread) {
            if (Thread.currentThread() != thread.owner) {
                throw new IllegalStateException("Cross-thread ParserInstance inspection refused");
            }
            int count = 0;
            LogHandler head = null;
            for (LogHandler candidate : ParserInstance.get().getHandlers()) {
                if (head == null) head = candidate;
                if (candidate == handler) count++;
            }
            thread.identityCount = count;
            thread.inspectionUnknown = false;
            if (count > 0) {
                // An observed registration starts a new active episode; older zero proof
                // remains historical but can no longer suppress UNKNOWN on a failed read.
                thread.directZero = false;
            }
            return new Inspection(count, head == handler);
        }

        /** Same-thread direct zero resolves every existing generation on this thread only. */
        private void proveDirectZeroLocked(ThreadRetention thread) {
            thread.identityCount = 0;
            thread.inspectionUnknown = false;
            thread.directZero = true;
            for (Generation generation : thread.generations) {
                generation.openResolved = true;
                generation.registration = RegistrationState.CONFIRMED_EMPTY;
                generation.closeResolved = true;
                generation.closeRegistration = RegistrationState.CONFIRMED_EMPTY;
            }
        }

        private Inspection inspectAndProveZeroLocked(ThreadRetention thread) {
            Inspection inspection = inspectLocked(thread);
            if (inspection.count == 0) proveDirectZeroLocked(thread);
            return inspection;
        }

        private void recordInspectionFailureLocked(ThreadRetention thread, Throwable failure) {
            // A failed later read cannot erase a successful direct-zero proof. A delegate open
            // attempt or observed registration clears directZero before this can happen.
            if (!thread.directZero) thread.inspectionUnknown = true;
            recordFailureLocked(failure);
        }

        private void recordFailureLocked(Throwable failure) {
            if (failure != null && !failures.contains(failure)) failures.add(failure);
        }

        private IllegalStateException protocolLocked(String message) {
            IllegalStateException failure = new IllegalStateException(message);
            recordFailureLocked(failure);
            return failure;
        }

        private void publishLocked() {
            status = computeStatusLocked();
        }

        private RetentionStatus computeStatusLocked() {
            boolean unknown = false;
            boolean active = false;
            int openAttempts = 0;
            int closeAttempts = 0;
            int delegateCloseAttempts = 0;
            int registeredThreads = 0;
            for (ThreadRetention thread : threads.values()) {
                if (thread.inspectionUnknown) unknown = true;
                if (thread.identityCount > 0) {
                    active = true;
                    registeredThreads++;
                }
                for (Generation generation : thread.generations) {
                    openAttempts++;
                    if (generation.closeAttempted) closeAttempts++;
                    delegateCloseAttempts += generation.closeAttempts;
                    if (!generation.openResolved
                            || generation.registration == RegistrationState.UNKNOWN) {
                        unknown = true;
                    }
                    if (generation.registration == RegistrationState.CONFIRMED_REGISTERED
                            && !generation.closeResolved) {
                        active = true;
                    }
                    if (generation.closeAttempted && !generation.closeResolved) active = true;
                    if (generation.closeRegistration == RegistrationState.UNKNOWN) unknown = true;
                    if (generation.closeRegistration == RegistrationState.CONFIRMED_REGISTERED) {
                        active = true;
                    }
                }
            }
            boolean quiescent = !unknown && !active;
            RegistrationState state = unknown
                    ? RegistrationState.UNKNOWN
                    : active ? RegistrationState.CONFIRMED_REGISTERED
                    : RegistrationState.CONFIRMED_EMPTY;
            String detail = "state=" + state + " openAttempts=" + openAttempts
                    + " closeAttempts=" + closeAttempts
                    + " delegateCloseAttempts=" + delegateCloseAttempts
                    + " registeredThreads=" + registeredThreads
                    + " failures=" + failures.size();
            return new RetentionStatus(quiescent, state, failures, detail);
        }

        private static Throwable combine(Throwable primary, Throwable additional) {
            if (primary == null) return additional;
            if (additional != null && additional != primary) primary.addSuppressed(additional);
            return primary;
        }

        private static RuntimeException propagate(Throwable throwable) {
            if (throwable instanceof RuntimeException) return (RuntimeException) throwable;
            if (throwable instanceof Error) throw (Error) throwable;
            return new IllegalStateException(throwable);
        }

        private enum ArbitrationState {
            UNCONFIRMED,
            ALREADY_ARBITRATED,
            SEALED
        }

        private static final class CompletionArbitration {
            private final ArbitrationState state;
            private final RetentionStatus status;
            private final CompletionSnapshot snapshot;
            private final Throwable failure;

            private CompletionArbitration(
                    ArbitrationState state,
                    RetentionStatus status,
                    CompletionSnapshot snapshot,
                    Throwable failure
            ) {
                this.state = state;
                this.status = status;
                this.snapshot = snapshot;
                this.failure = failure;
            }

            private static CompletionArbitration unconfirmed(RetentionStatus status) {
                return new CompletionArbitration(
                        ArbitrationState.UNCONFIRMED, status, null, null);
            }

            private static CompletionArbitration alreadyArbitrated() {
                return new CompletionArbitration(
                        ArbitrationState.ALREADY_ARBITRATED, null, null, null);
            }

            private static CompletionArbitration sealed(
                    CompletionSnapshot snapshot,
                    Throwable failure
            ) {
                return new CompletionArbitration(
                        ArbitrationState.SEALED, snapshot.status, snapshot, failure);
            }

            private ArbitrationState state() {
                return state;
            }

            private RetentionStatus status() {
                return status;
            }

            private CompletionSnapshot snapshot() {
                return snapshot;
            }

            private Throwable failure() {
                return failure;
            }
        }

        private static final class CompletionSnapshot {
            private final RetentionStatus status;
            private final List<LogEntry> entries;
            private final List<DiagnosticEntry> diagnostics;

            private CompletionSnapshot(
                    RetentionStatus status,
                    List<LogEntry> entries,
                    List<DiagnosticEntry> diagnostics
            ) {
                this.status = status;
                this.entries = entries;
                this.diagnostics = diagnostics;
            }

            private RetentionStatus status() {
                return status;
            }

            private List<LogEntry> entries() {
                return entries;
            }

            private List<DiagnosticEntry> diagnostics() {
                return diagnostics;
            }
        }

        private static final class ThreadRetention {
            private final Thread owner;
            private final List<Generation> generations = new ArrayList<>();
            private int identityCount;
            private boolean inspectionUnknown;
            private boolean directZero;

            private ThreadRetention(Thread owner) {
                this.owner = owner;
            }
        }

        private static final class Generation {
            private final long id;
            @SuppressWarnings("unused")
            private final ThreadRetention owner;
            private int beforeOpenCount;
            private int afterOpenCount;
            private boolean openResolved;
            private boolean delegateOpenAttempted;
            private RegistrationState registration = RegistrationState.UNKNOWN;
            private Throwable openFailure;
            private boolean closeAttempted;
            private boolean closeResolved;
            private boolean closeReturned;
            private boolean closeRefused;
            private int closeAttempts;
            private int beforeCloseCount;
            private int afterCloseCount;
            private RegistrationState closeRegistration;
            private Throwable closeFailure;

            private Generation(long id, ThreadRetention owner) {
                this.id = id;
                this.owner = owner;
            }
        }

        private static final class Inspection {
            private final int count;
            private final boolean headIsHandler;

            private Inspection(int count, boolean headIsHandler) {
                this.count = count;
                this.headIsHandler = headIsHandler;
            }
        }
    }

    private static final class RealSkriptAccess implements SkriptAccess {
        @Override
        public Set<Script> loadedScripts() {
            return ScriptLoader.getLoadedScripts();
        }

        @Override
        public ScriptInfo unloadScripts(Set<Script> scripts) {
            return ScriptLoader.unloadScripts(scripts);
        }

        @Override
        public CompletableFuture<ScriptInfo> loadScripts(Set<File> files, OpenCloseable closeable) {
            return ScriptLoader.loadScripts(files, closeable);
        }

        @Override
        public boolean isAsync() {
            return ScriptLoader.isAsync();
        }

        @Override
        public LogCapture startRetainingLog() {
            // B5: production always creates the real managed capture; there is no
            // silent fallback to a legacy or dual-interface capture.
            return new ManagedLogCapture();
        }

        @Override
        public void logAll(Collection<LogEntry> entries) {
            SkriptLogger.logAll(entries);
        }
    }
}
