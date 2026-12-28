package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.EvosLabsPlugin;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.api.EvosApiClient;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.ServerFingerprint;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.log.ConsoleCapture;
import com.evoslabs.plugin.log.ConsoleDiagnostics;
import com.evoslabs.plugin.skript.SkriptBridge;
import com.evoslabs.plugin.skript.SkriptBridgeFactory;
import com.evoslabs.plugin.skript.SkriptContext;
import com.evoslabs.plugin.skript.UnsupportedSkriptException;
import com.evoslabs.plugin.util.PluginScheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Runs claimed sync jobs one at a time and gives each accepted job one
 * terminal finalizer.
 *
 * <p>Skript and retention-handler work is main-confined. HTTP, hashing, file
 * writes, state saving, and result posting run asynchronously. No thread waits
 * for a reload future: main work continues through scheduler callbacks and a
 * single deadline arbitrates startup, cooperative cancellation, and finalization.</p>
 */
public final class SyncJobRunner implements JobRunner {
    private static final long DEFAULT_TIMEOUT_MS = 60_000L;
    private static final String TIMEOUT_MESSAGE =
            "Skript reload timed out; the result is posted only after actual reload termination";

    private final EvosLabsPlugin plugin;
    private final PluginScheduler scheduler;
    private final Supplier<PluginSettings> settings;
    private final SyncStateStore stateStore;
    private final Supplier<EvosApiClient> api;
    private final Path backupRoot;
    private final FileSyncer fileSyncer = new FileSyncer();
    private final Clock clock;
    private final BridgeProvider bridgeProvider;
    private final Supplier<ApiTypes.ServerInfo> fingerprint;
    private final Supplier<ConsoleCapture> captureFactory;
    private final Supplier<List<String>> registeredCommands;
    private final Logger logger;

    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lifecycleLock = new Object();

    /* Guarded by lifecycleLock. */
    private JobContext active;
    private JobContext handoff;
    private CompletableFuture<Void> closeFuture;

    public SyncJobRunner(
            EvosLabsPlugin plugin,
            PluginScheduler scheduler,
            Supplier<PluginSettings> settings,
            ServerTokenStore tokenStore,
            SyncStateStore stateStore,
            Supplier<EvosApiClient> api,
            Path backupRoot
    ) {
        this(plugin, scheduler, settings, tokenStore, stateStore, api, backupRoot,
                Clock.systemUTC(), null, null, null, plugin.getLogger(),
                RegisteredCommands::capture);
    }

    /**
     * Injectable constructor for deterministic runner tests and other clean
     * scheduler/bridge boundaries. The production constructor above supplies
     * the Bukkit fingerprint, bridge factory, console capture, and system clock.
     * The token-store parameter remains in the public wiring contract, but a
     * claimed job never rereads it: its run-token is authoritative.
     */
    public SyncJobRunner(
            EvosLabsPlugin plugin,
            PluginScheduler scheduler,
            Supplier<PluginSettings> settings,
            ServerTokenStore tokenStore,
            SyncStateStore stateStore,
            Supplier<EvosApiClient> api,
            Path backupRoot,
            Clock clock,
            BridgeProvider bridgeProvider,
            Supplier<ApiTypes.ServerInfo> fingerprint,
            Supplier<ConsoleCapture> captureFactory,
            Logger logger
    ) {
        this(plugin, scheduler, settings, tokenStore, stateStore, api, backupRoot,
                clock, bridgeProvider, fingerprint, captureFactory, logger,
                RegisteredCommands::capture);
    }

    /** Full injection seam, including the main-thread command registration probe. */
    public SyncJobRunner(
            EvosLabsPlugin plugin,
            PluginScheduler scheduler,
            Supplier<PluginSettings> settings,
            ServerTokenStore tokenStore,
            SyncStateStore stateStore,
            Supplier<EvosApiClient> api,
            Path backupRoot,
            Clock clock,
            BridgeProvider bridgeProvider,
            Supplier<ApiTypes.ServerInfo> fingerprint,
            Supplier<ConsoleCapture> captureFactory,
            Logger logger,
            Supplier<List<String>> registeredCommands
    ) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.settings = settings;
        this.stateStore = stateStore;
        this.api = api;
        this.backupRoot = backupRoot;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.bridgeProvider = bridgeProvider;
        this.fingerprint = fingerprint != null ? fingerprint : () -> ServerFingerprint.capture(
                settings.get().serverName(), plugin.getDescription().getVersion());
        this.captureFactory = captureFactory != null ? captureFactory : ConsoleCapture::new;
        this.registeredCommands = registeredCommands != null
                ? registeredCommands : RegisteredCommands::capture;
        this.logger = logger != null ? logger : plugin.getLogger();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    /** Called on the server thread when a poll returns a job. */
    @Override
    public RunResult run(String projectId, ApiTypes.JobRef job, String token) {
        JobContext context = new JobContext(projectId, job, token, clock.millis());
        boolean activate = false;
        synchronized (lifecycleLock) {
            if (closed.get()) return RunResult.CLOSED;
            if (active == null) {
                active = context;
                running.set(true);
                activate = true;
            } else if (handoff == null) {
                // Reserve the one handoff slot before external capture work.
                // Reserved contexts count for capacity and close draining but
                // are not promoted or activated until capture completes.
                handoff = context;
                running.set(true);
            } else {
                logger.info("A sync is already running and one handoff is pending; ignoring job " + job.id);
                return RunResult.BUSY;
            }
        }

        // Never hold lifecycleLock across the external fingerprint call, and
        // never replace the claimed token with tokenStore.read(). CLOSED/BUSY
        // claims returned above without doing this accepted-claim capture.
        try {
            ApiTypes.ServerInfo captured = fingerprint.get();
            context.info = captured == null ? emptyInfo() : captured;
        } catch (Throwable throwable) {
            context.info = emptyInfo();
            context.claimFailure = throwable;
        }

        synchronized (context.lock) {
            context.claimCaptureComplete = true;
        }
        // Claim capture occupies the first preparation slot. If close raced
        // capture, this retries the preserved request after the capture exits.
        endPreparation(context);
        boolean promoted = promoteReserved(context);
        if (promoted && closed.get()) {
            failNotStarted(context);
        } else if (activate || promoted) {
            activate(context);
        }
        return RunResult.ACCEPTED;
    }

    /** Promote a captured handoff only when the previous active slot is empty. */
    private boolean promoteReserved(JobContext context) {
        synchronized (lifecycleLock) {
            if (active != null || handoff != context || !context.claimCaptureComplete) return false;
            active = context;
            handoff = null;
            running.set(true);
            return true;
        }
    }

    /**
     * Reject new claims and drain accepted work. Repeated calls return the same
     * future and retry main-shutdown handle cancellation, which is intentional:
     * ModernSkriptBridge uses a repeated main cancel to repair deferred work
     * after scheduler rejection or a failed retention stop.
     */
    @Override
    public CompletableFuture<Void> close() {
        JobContext current;
        JobContext waiting;
        boolean completeNow = false;
        synchronized (lifecycleLock) {
            if (closeFuture == null) closeFuture = new CompletableFuture<>();
            closed.set(true);
            current = active;
            waiting = handoff;
            if (current == null && waiting != null && waiting.claimCaptureComplete) {
                // Defensive restoration is permitted only after claim capture;
                // an unfinished reservation still owns the close drain.
                active = waiting;
                handoff = null;
                current = waiting;
                waiting = null;
            }
            completeNow = current == null && waiting == null;
        }

        if (waiting != null) {
            synchronized (waiting.lock) {
                waiting.closeRequested = true;
            }
            cancelScheduled(waiting);
            closeCapture(waiting);
        }
        if (current != null) requestClose(current);
        if (completeNow) {
            CompletableFuture<Void> future;
            synchronized (lifecycleLock) {
                future = closeFuture;
            }
            future.complete(null);
        }
        return currentCloseFuture();
    }

    private CompletableFuture<Void> currentCloseFuture() {
        synchronized (lifecycleLock) {
            return closeFuture;
        }
    }

    // ── activation and non-blocking preparation ──────────────────────

    private void activate(JobContext context) {
        synchronized (context.lock) {
            if (context.terminal.get() || context.phase != Phase.SCHEDULED
                    || context.deferredTerminal != null) return;
            if (!context.claimCaptureComplete) return;
            context.startedAt = clock.millis();
            long timeout = DEFAULT_TIMEOUT_MS;
            try {
                timeout = Math.max(0L, settings.get().reloadTimeoutMs());
            } catch (Throwable throwable) {
                context.claimFailure = throwable;
            }
            context.timeoutMs = timeout;
            context.deadline = saturatedAdd(context.startedAt, timeout);
        }

        if (context.claimFailure != null) {
            failPreparation(context, context.claimFailure);
            return;
        }
        scheduleTimeout(context);
        if (context.terminal.get()) return;
        submitMain(context, () -> runPreparation(context, () -> resolveBridgeOnMain(context)), true);
    }

    private void scheduleTimeout(JobContext context) {
        long delay = Math.max(0L, context.deadline - clock.millis());
        ExecutionClaim execution = new ExecutionClaim(() -> onTimeout(context));
        try {
            PluginScheduler.Handle handle = scheduler.runAsyncLater(execution, delay);
            track(context, handle, true);
        } catch (RuntimeException rejection) {
            // Submission failure is not evidence that the deadline elapsed.
            // Preserve the scheduler/preparation failure through the same
            // terminal arbitration; actual deadline checks still call onTimeout.
            runRejection(() -> failPreparation(context, rejection));
        }
    }

    private void resolveBridgeOnMain(JobContext context) {
        if (!scheduler.isMainThread()) {
            failPreparation(context, new IllegalStateException("Skript resolution must run on main"));
            return;
        }
        if (deadlineReached(context)) {
            onTimeout(context);
            return;
        }

        BridgeSession session;
        synchronized (context.lock) {
            if (!canPrepareLocked(context)) return;
            try {
                session = openBridge(context);
                if (session == null) {
                    session = BridgeSession.failure("Skript is not installed on this server, so nothing can be loaded.");
                }
                context.bridge = session.bridge();
                context.managedRoot = session.managedRoot();
                context.bridgeFailure = session.failureMessage();
            } catch (Throwable throwable) {
                failPreparationLocked(context, throwable);
                return;
            }
        }

        if (context.bridgeFailure != null) {
            failValidation(context, context.bridgeFailure);
            return;
        }
        if (context.bridge == null || context.managedRoot == null) {
            failValidation(context, "Skript's scripts folder is not available.");
            return;
        }
        submitAsync(context, () -> runPreparation(context, () -> prepareHttp(context)), true);
    }

    private BridgeSession openBridge(JobContext context) throws Exception {
        if (bridgeProvider != null) return bridgeProvider.open(settings.get());

        SkriptContext skript = SkriptContext.detect();
        if (!skript.available()) {
            return BridgeSession.failure("Skript is not installed on this server, so nothing can be loaded.");
        }
        Path managedRoot;
        try {
            managedRoot = skript.managedRoot(settings.get().scriptsFolder());
        } catch (IOException exception) {
            return BridgeSession.failure(
                    "The EvosLabs scripts folder could not be created: " + exception.getMessage());
        }
        if (managedRoot == null) {
            return BridgeSession.failure("Skript's scripts folder is not available.");
        }
        try {
            SkriptBridge bridge = SkriptBridgeFactory.create(skript, managedRoot, scheduler).orElse(null);
            if (bridge == null) {
                return BridgeSession.failure("Skript is not installed on this server, so nothing can be loaded.");
            }
            return new BridgeSession(bridge, managedRoot);
        } catch (UnsupportedSkriptException exception) {
            return BridgeSession.failure(
                    "Skript is installed but its API is unsupported: " + exception.getMessage());
        }
    }

    private void prepareHttp(JobContext context) {
        if (!preparationActive(context)) return;
        if (context.token == null || context.token.isBlank()) {
            logger.warning("A sync job was claimed but no server token exists; ignoring it.");
            failValidation(context, "A sync job was claimed but no server token exists; ignoring it.");
            return;
        }

        try {
            ApiTypes.Snapshot snapshot = api.get().snapshot(context.token);
            if (!preparationActive(context)) return;
            if (snapshot == null) throw new IOException("The API returned no snapshot");
            context.snapshot = snapshot;

            SyncState state = stateStore.load();
            if (state.projectId == null) state.projectId = context.projectId;
            context.state = state;

            Set<String> allManaged = new LinkedHashSet<>();
            for (ApiTypes.FileEntry file : snapshot.files) allManaged.add(file.path);
            allManaged.addAll(state.files.keySet());
            context.allManaged = List.copyOf(allManaged);
            context.diskHashes = diskHashes(context.managedRoot, allManaged);
        } catch (Throwable throwable) {
            failPreparation(context, throwable);
            return;
        }
        submitMain(context, () -> runPreparation(context, () -> loadedPathsOnMain(context)), true);
    }

    private void loadedPathsOnMain(JobContext context) {
        if (!scheduler.isMainThread()) {
            failPreparation(context, new IllegalStateException("Skript loaded-path access must run on main"));
            return;
        }
        if (deadlineReached(context)) {
            onTimeout(context);
            return;
        }
        synchronized (context.lock) {
            if (!canPrepareLocked(context)) return;
            try {
                context.loadedPaths = context.bridge.loadedManagedPaths(context.allManaged);
            } catch (Throwable throwable) {
                failPreparationLocked(context, throwable);
                return;
            }
        }
        submitAsync(context, () -> runPreparation(context, () -> planAndWrite(context)), true);
    }

    private void planAndWrite(JobContext context) {
        if (!preparationActive(context)) return;
        try {
            SyncPlanner.Plan plan = SyncPlanner.plan(
                    context.snapshot,
                    context.state,
                    context.diskHashes,
                    context.loadedPaths,
                    context.info.skriptVersion,
                    context.job.fullReload
            );
            context.plan = plan;

            List<ApiTypes.FileContent> fetched = List.of();
            if (!plan.write().isEmpty()) {
                List<String> paths = plan.write().stream().map(file -> file.path).toList();
                fetched = api.get().files(context.token, context.snapshot.snapshotId, paths);
                Map<String, ApiTypes.FileContent> byPath = new LinkedHashMap<>();
                for (ApiTypes.FileContent file : fetched) byPath.put(file.path, file);
                for (ApiTypes.FileEntry expected : plan.write()) {
                    ApiTypes.FileContent actual = byPath.get(expected.path);
                    if (actual == null || !expected.sha256.equals(actual.sha256)) {
                        failValidation(context,
                                "The project changed while it was being synced. No scripts were reloaded; retry.");
                        return;
                    }
                }
            }
            if (!preparationActive(context)) return;

            context.files = fileSyncer.apply(
                    context.managedRoot,
                    backupRoot,
                    fetched,
                    plan.delete(),
                    plan.backups()
            );
            // Close may have been requested while apply was blocked. Do not
            // build a result or submit reload work after that callback exits.
            if (!preparationActive(context)) return;
        } catch (Throwable throwable) {
            failPreparation(context, throwable);
            return;
        }

        try {
            if (!settings.get().autoReload()
                    || (context.plan.reload().isEmpty() && context.plan.unload().isEmpty())) {
                // No Skript work exists in this branch, so async result building is
                // safe and still converges on the same terminal finalizer.
                ApiTypes.SyncResult result = buildResult(context, null, List.of(), context.files);
                finishOnce(context, result, null, true);
                return;
            }
        } catch (Throwable throwable) {
            failPreparation(context, throwable);
            return;
        }
        submitMain(context, () -> startReloadOnMain(context), true);
    }

    // ── reload start, timeout, and actual termination ────────────────

    private void startReloadOnMain(JobContext context) {
        if (!scheduler.isMainThread()) {
            failPreparation(context, new IllegalStateException("Skript reload must run on main"));
            return;
        }
        if (deadlineReached(context)) {
            onTimeout(context);
            return;
        }
        boolean startWin = false;
        boolean ignoreStart = false;
        boolean finishClosed = false;
        boolean finishTimeout = false;
        synchronized (context.lock) {
            if (context.terminal.get() || context.phase != Phase.SCHEDULED
                    || context.deferredTerminal != null) {
                // In particular, a duplicate start callback must not manufacture
                // a timeout after another callback already started healthy work.
                ignoreStart = true;
            } else if (closed.get() || context.timedOut.get()) {
                finishClosed = closed.get();
                finishTimeout = !finishClosed;
            } else if (clock.millis() >= context.deadline) {
                // The main queue may be drained after both tasks are due. The
                // deadline check makes timeout win even if the main task is
                // polled first; no bridge call is made in that case.
                finishTimeout = true;
            } else {
                context.phase = Phase.STARTED;
                context.startCallFinished = false;
                startWin = true;
            }
        }
        if (!startWin) {
            if (ignoreStart) return;
            if (finishClosed) failNotStarted(context);
            else if (finishTimeout) onTimeout(context);
            return;
        }

        Throwable startFailure = null;
        try {
            ConsoleCapture capture = captureFactory.get();
            if (capture == null) throw new IllegalStateException("No console capture available");
            context.capture = capture;
            capture.start();
            SkriptBridge.ReloadHandle handle = context.bridge.reload(new SkriptBridge.ReloadRequest(
                    List.copyOf(context.plan.reload()),
                    List.copyOf(context.plan.unload()),
                    List.copyOf(context.allManaged),
                    context.plan.fullReload(),
                    settings.get().verifyWindowMs()
            ));
            if (handle == null) throw new IllegalStateException("Skript returned no reload handle");
            context.handle = handle;
            CompletableFuture<SkriptBridge.ReloadReport> completion = handle.completion();
            if (completion == null) throw new IllegalStateException("Skript returned no reload completion");
            // Subscription is outside the initial-start catch's scheduler
            // submission path; callback rejection has its own convergence below.
            completion.whenComplete((report, failure) -> onReloadComplete(context, report, failure));
        } catch (Throwable throwable) {
            startFailure = throwable;
        } finally {
            context.startCallFinished = true;
        }

        if (startFailure != null) {
            if (context.handle == null) closeCapture(context);
            failReloadStart(context, startFailure);
            return;
        }
        if (context.timedOut.get() || context.deferredFailure != null) {
            cancelHandleOffMain(context);
        }
    }

    private void onTimeout(JobContext context) {
        boolean finishBeforeStart = false;
        boolean cancelStarted = false;
        synchronized (context.lock) {
            if (context.terminal.get()) return;
            // Phase inspection and the timeout mark share the start/finish
            // lock. A stale SCHEDULED read can never finish a newly started
            // reload while its handle is alive.
            if (context.phase == Phase.SCHEDULED
                    && context.timedOut.compareAndSet(false, true)) {
                finishBeforeStart = true;
            } else if (context.phase == Phase.STARTED
                    && context.timedOut.compareAndSet(false, true)) {
                cancelStarted = true;
            }
        }
        if (finishBeforeStart) {
            cancelScheduled(context);
            closeCapture(context);
            ApiTypes.SyncResult result = failureResult(context,
                    "Skript reload timed out before main-thread start");
            // The terminal winner recognizes this sole timeout error; do not
            // mark the diagnostic flag before the terminal CAS has won.
            finishOnce(context, result, null);
            return;
        }
        if (cancelStarted) {
            // Cooperative timeout cancellation is deliberately off-main. It
            // does not clear running, close the result, or assume cancel is
            // synchronous while Skript work remains alive.
            cancelHandleOffMain(context);
        }
    }

    private void cancelHandleOffMain(JobContext context) {
        SkriptBridge.ReloadHandle handle = context.handle;
        if (handle == null) return;
        if (!scheduler.isMainThread()) {
            try {
                handle.cancel();
            } catch (Throwable failure) {
                recordDeferredFailure(context, failure);
            }
            return;
        }
        ExecutionClaim execution = new ExecutionClaim(handle::cancel);
        try {
            PluginScheduler.Handle handleForCancel = scheduler.runAsync(execution);
            track(context, handleForCancel, true);
        } catch (RuntimeException rejection) {
            // Never turn a timeout into main-shutdown cancellation or an early
            // result. A later main close can retry with main semantics.
            runRejection(() -> recordDeferredFailure(context, rejection));
        }
    }

    private void onReloadComplete(
            JobContext context,
            SkriptBridge.ReloadReport report,
            Throwable failure
    ) {
        if (context.terminal.get()) {
            closeCapture(context);
            return;
        }
        if (context.completionTask != null) return;
        context.completionReport = report;
        context.completionFailure = unwrap(failure);
        Runnable completionTask = () -> completeAfterReload(context);
        context.completionTask = completionTask;
        scheduleCompletionForContext(context, completionTask);
    }

    private void scheduleCompletionForContext(JobContext context, Runnable completionTask) {
        ExecutionClaim execution = new ExecutionClaim(completionTask);
        try {
            // Immediate convergence on the main thread; close never cancels it
            // and never runs this main-only task on the calling worker.
            PluginScheduler.Handle handle = scheduler.runOnMain(execution);
            track(context, handle, false);
        } catch (RuntimeException rejection) {
            if (scheduler.isMainThread()) {
                execution.run();
            } else {
                runRejection(() -> rejectCompletionOffMain(context, rejection));
            }
        }
    }

    private void rejectCompletionOffMain(JobContext context, RuntimeException rejection) {
        if (!context.completionTaskRan.compareAndSet(false, true)) return;
        // Only asynchronous state/HTTP convergence happens on this worker.
        // Capture's own lifecycle is thread-safe; no Skript/handler/report
        // cleanup is moved off-main.
        closeCapture(context);
        Throwable deferred = context.deferredFailure;
        String message = deferred != null
                ? "Skript reload failed: " + describe(deferred)
                : "Skript reload completion was rejected: " + describe(rejection);
        finishOnce(context, failureResult(context, message), context.completionReport);
    }

    private void completeAfterReload(JobContext context) {
        if (!context.completionTaskRan.compareAndSet(false, true)) return;
        if (context.terminal.get()) {
            closeCapture(context);
            return;
        }
        if (!scheduler.isMainThread()) {
            // Defensive guard: main-only capture/report processing is never
            // executed inline on a worker, even after a bad scheduler adapter.
            closeCapture(context);
            finishOnce(context, failureResult(context,
                    "Skript reload completion was rejected off-main"), context.completionReport);
            return;
        }

        try {
            List<SkriptBridge.Diagnostic> diagnostics = diagnosticsOnMain(context);
            context.registeredCommands = captureRegisteredCommands();
            Throwable failure = context.deferredFailure != null
                    ? context.deferredFailure
                    : context.completionFailure;
            // finishOnce appends every distinct direct/deferred terminal failure
            // after result construction, where wire-cap priority is assigned.
            ApiTypes.SyncResult result;
            if (context.plan == null || context.snapshot == null) {
                result = failureResult(context, failure == null
                        ? "Skript reload finished without a sync plan"
                        : "Skript reload failed: " + describe(failure));
            } else {
                result = buildResult(context, context.completionReport, diagnostics, context.files);
            }
            finishOnce(context, result, context.completionReport,
                    failure == null && context.plan != null && context.snapshot != null);
        } catch (Throwable failure) {
            closeCapture(context);
            finishOnce(context, failureResult(context,
                    "Skript reload failed: " + describe(failure)), context.completionReport);
        }
    }

    /** Main-thread only; a probe failure omits the field instead of failing the job. */
    private List<String> captureRegisteredCommands() {
        if (!scheduler.isMainThread()) return null;
        try {
            List<String> commands = registeredCommands.get();
            return commands == null ? null : List.copyOf(commands);
        } catch (Throwable failure) {
            logger.log(Level.FINE, "Could not list registered commands", failure);
            return null;
        }
    }

    private List<SkriptBridge.Diagnostic> diagnosticsOnMain(JobContext context) {
        List<SkriptBridge.Diagnostic> diagnostics = new ArrayList<>();
        if (context.completionReport != null && context.completionReport.diagnostics() != null) {
            diagnostics.addAll(context.completionReport.diagnostics());
        }
        if (context.capture != null) {
            stopCapture(context);
            closeCapture(context);
            diagnostics.addAll(ConsoleDiagnostics.from(
                    context.capture.lines(), context.allManaged, context.managedRoot));
        }
        return dedupe(diagnostics);
    }

    // ── one terminal finalizer ───────────────────────────────────────

    private void failPreparation(JobContext context, Throwable throwable) {
        failPreparationLocked(context, throwable);
    }

    /** Caller may hold context.lock; no main-only call is made by this method. */
    private void failPreparationLocked(JobContext context, Throwable throwable) {
        if (context.terminal.get()) return;
        if (context.closeRequested && context.phase == Phase.STARTED) {
            recordDeferredFailure(context, throwable);
        }
        if (isLiveReload(context)) {
            recordDeferredFailure(context, throwable);
            cancelHandleOffMain(context);
            return;
        }
        finishOnce(context, failureResult(context,
                "The plugin could not complete the sync: " + describe(throwable)), null);
    }

    private void failReloadStart(JobContext context, Throwable throwable) {
        if (context.terminal.get()) return;
        if (context.closeRequested) recordDeferredFailure(context, throwable);
        if (isLiveReload(context)) {
            recordDeferredFailure(context, throwable);
            cancelHandleOffMain(context);
            return;
        }
        finishOnce(context, failureResult(context,
                "Skript reload failed: " + describe(throwable)), null);
    }

    private void failValidation(JobContext context, String message) {
        if (context.terminal.get()) return;
        if (context.closeRequested && context.phase == Phase.STARTED) {
            recordDeferredFailure(context, new IllegalStateException(message));
        }
        if (isLiveReload(context)) {
            recordDeferredFailure(context, new IllegalStateException(message));
            cancelHandleOffMain(context);
            return;
        }
        finishOnce(context, failureResult(context, message), null);
    }

    private void recordDeferredFailure(JobContext context, Throwable failure) {
        synchronized (context.lock) {
            if (context.deferredFailure == null) context.deferredFailure = failure;
        }
    }

    private boolean isLiveReload(JobContext context) {
        if (context.phase != Phase.STARTED) return false;
        if (!context.startCallFinished) return true;
        SkriptBridge.ReloadHandle handle = context.handle;
        if (handle == null) return false;
        try {
            return !handle.completion().isDone();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void finishOnce(
            JobContext context,
            ApiTypes.SyncResult result,
            SkriptBridge.ReloadReport report
    ) {
        finishOnce(context, result, report, false);
    }

    private void finishOnce(
            JobContext context,
            ApiTypes.SyncResult result,
            SkriptBridge.ReloadReport report,
            boolean updateState
    ) {
        boolean deferLiveReload = false;
        boolean deferPreparation = false;
        boolean started = false;
        Throwable deferredFailure = null;
        synchronized (context.lock) {
            if (context.terminal.get() || context.phase == Phase.TERMINATED) return;
            if (context.phase == Phase.SCHEDULED
                    && context.preparationInFlight > 0) {
                // Every terminal path preserves its first complete request while
                // accepted preparation drains. Later exits cannot replace it.
                if (context.deferredTerminal == null) {
                    context.deferredTerminal = new TerminalRequest(result, report, updateState);
                }
                deferPreparation = true;
            } else if (context.phase == Phase.STARTED
                    && context.completionTask == null
                    && !(context.startCallFinished && context.handle == null)) {
                // A preparation/close/timeout failure may race the start
                // transition. It must not win terminal while actual Skript
                // work is alive; the completion callback will retry with the
                // recorded failure after actual termination.
                if (context.deferredFailure == null) {
                    context.deferredFailure = new IllegalStateException(
                            "Terminal completion requested while reload work is alive");
                }
                deferLiveReload = true;
            } else {
                // The first deferred request wins even if another exit reaches
                // this arbitration after the drain but before the retry call.
                TerminalRequest first = context.deferredTerminal;
                if (first != null) {
                    result = first.result();
                    report = first.report();
                    updateState = first.updateState();
                }
                // This CAS is the sole terminal arbitration point. It wins before
                // any asynchronous state saving or HTTP posting is submitted.
                if (!context.terminal.compareAndSet(false, true)) return;
                if (first != null) context.deferredTerminal = null;
                started = context.phase == Phase.STARTED;
                context.phase = Phase.FINALIZING;
                context.updateStateOnFinalize = updateState;
                deferredFailure = context.deferredFailure;
            }
        }
        if (deferPreparation) return;
        if (deferLiveReload) {
            cancelHandleOffMain(context);
            return;
        }

        if (result == null) result = failureResult(context, "The sync job failed");
        List<String> terminalFailureMessages = started
                ? failureMessages(context, deferredFailure)
                : List.of();
        for (String message : terminalFailureMessages) {
            if (!hasErrorMessage(result, message)) {
                result.errors.add(new ApiTypes.Diagnostic(null, null, "error", message));
            }
        }
        if (!terminalFailureMessages.isEmpty()) context.updateStateOnFinalize = false;
        if (context.timedOut.get() && context.timeoutDiagnosticAdded.compareAndSet(false, true)) {
            if (!hasTimeoutDiagnostic(result)) {
                result.errors.add(new ApiTypes.Diagnostic(null, null, "error", TIMEOUT_MESSAGE));
            }
        }
        if (!result.errors.isEmpty()) result.ok = false;
        // Preserve complete state-affecting error information before the
        // wire payload is truncated. updateState must not recompute clean
        // paths from only the first 200 diagnostics.
        context.finalErrorSummary = ErrorSummary.from(result.errors);
        boundDiagnostics(result, terminalFailureMessages, context.timedOut.get());
        context.finalResult = result;
        context.finalReport = report;
        submitFinalizer(context);
    }

    private void submitFinalizer(JobContext context) {
        ExecutionClaim execution = new ExecutionClaim(() -> finalize(context));
        try {
            // Deliberately not tracked as cancellable close work: close must
            // wait for this finalizer rather than cancel its only running-clear.
            scheduler.runAsync(execution);
        } catch (RuntimeException rejection) {
            // The finalizer contains no Skript/retention/main-only call. On an
            // off-main worker it runs directly as required. If submission is
            // rejected while on main, use a daemon fallback worker rather than
            // performing network/state I/O on the server thread. Drain ownership
            // remains the context's terminated future and the runner close future.
            if (!scheduler.isMainThread()) {
                execution.run();
                return;
            }
            Thread fallback = new Thread(execution, "evoslabs-sync-finalizer");
            fallback.setDaemon(true);
            try {
                fallback.start();
            } catch (Throwable failure) {
                // Thread creation failure is exceptional even for this fallback;
                // retain terminal convergence rather than strand the claim.
                execution.runIfFirst(() -> finalize(context));
            }
        }
    }

    private void finalize(JobContext context) {
        if (!context.finalizerStarted.compareAndSet(false, true)) return;
        try {
            if (context.updateStateOnFinalize
                    && context.plan != null && context.snapshot != null && context.state != null) {
                try {
                    updateState(context, context.finalReport, context.finalResult);
                    stateStore.save(context.state);
                } catch (Throwable failure) {
                    logFinalizationFailure("Could not save the sync state", failure);
                }
            }

            if (context.token != null && !context.token.isBlank()
                    && context.postAttempted.compareAndSet(false, true)) {
                // Mark before the supplier/call so even a throwing API client
                // or a submit-then-throw scheduler cannot cause a second attempt.
                try {
                    api.get().postResult(context.token, context.job.id, context.finalResult);
                } catch (Throwable failure) {
                    if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                    logFinalizationFailure("Could not report the sync result", failure);
                }
            }
        } finally {
            synchronized (context.lock) {
                context.phase = Phase.TERMINATED;
            }
            try {
                // running is cleared only here, in the terminal finalizer's
                // finally path, after state/post processing has finished.
                onFinalizerComplete(context);
            } finally {
                context.terminated.complete(null);
            }
        }
    }

    private void logFinalizationFailure(String message, Throwable failure) {
        if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        logger.log(Level.WARNING, message, failure);
    }

    private void onFinalizerComplete(JobContext context) {
        JobContext next = null;
        boolean failNext = false;
        boolean completeClose = false;
        boolean capturePending = false;
        synchronized (lifecycleLock) {
            if (active != context) return;
            active = null;
            if (handoff != null) {
                if (handoff.claimCaptureComplete) {
                    next = handoff;
                    handoff = null;
                    active = next;
                    failNext = closed.get();
                } else {
                    // The reservation remains in the handoff slot. Its capture
                    // thread promotes it through promoteReserved after capture.
                    capturePending = true;
                    running.set(true);
                }
            }
            if (active == null && !capturePending) {
                running.set(false);
                completeClose = closed.get() && closeFuture != null;
            }
        }

        if (next != null) {
            try {
                if (failNext) failNotStarted(next);
                else activate(next);
            } catch (Throwable failure) {
                failPreparation(next, failure);
            }
        }
        if (completeClose) {
            CompletableFuture<Void> future;
            synchronized (lifecycleLock) {
                future = closeFuture;
            }
            if (future != null) future.complete(null);
        }
    }

    private void failNotStarted(JobContext context) {
        synchronized (context.lock) {
            // New preparation callbacks are rejected once this flag is set;
            // existing callbacks are counted and must exit before finishOnce.
            context.closeRequested = true;
            if (context.terminal.get() || context.phase != Phase.SCHEDULED) return;
        }
        cancelScheduled(context);
        closeCapture(context);
        TerminalRequest deferred;
        synchronized (context.lock) {
            if (context.terminal.get() || context.phase != Phase.SCHEDULED
                    || context.preparationInFlight > 0) return;
            deferred = context.deferredTerminal;
        }
        if (deferred != null) {
            finishOnce(context, deferred.result(), deferred.report(), deferred.updateState());
            return;
        }
        String message;
        if (context.claimFailure != null) {
            message = "The plugin could not complete the sync: " + describe(context.claimFailure);
        } else if (context.deferredFailure != null) {
            message = "The plugin could not complete the sync: " + describe(context.deferredFailure);
        } else {
            message = "Sync runner closed before the job started";
        }
        finishOnce(context, failureResult(context, message), null);
    }

    // ── close draining ───────────────────────────────────────────────

    private void requestClose(JobContext context) {
        synchronized (context.lock) {
            context.closeRequested = true;
        }
        cancelScheduled(context);
        closeCapture(context);
        if (context.terminal.get()) return;

        if (scheduler.isMainThread()) {
            closeOnMain(context);
            return;
        }
        ExecutionClaim execution = new ExecutionClaim(() -> closeOnMain(context));
        try {
            PluginScheduler.Handle handle = scheduler.runOnMain(execution);
            track(context, handle, false);
        } catch (RuntimeException rejection) {
            runRejection(() -> onCloseSubmissionRejected(context, rejection));
        }
    }

    private void onCloseSubmissionRejected(JobContext context, RuntimeException rejection) {
        if (context.phase == Phase.SCHEDULED) {
            // No main-only work is needed for a not-started failure.
            failValidation(context, "Sync runner close was rejected: " + describe(rejection));
        } else {
            // Do not invoke main-shutdown ReloadHandle.cancel off-main.
            // If actual completion already fired, its pending main task is
            // not the only remaining convergence path: finish through the
            // same off-main terminal arbitration now. Live work still waits.
            recordDeferredFailure(context, rejection);
            convergeFiredCompletionOffMain(context, rejection);
        }
    }

    private void convergeFiredCompletionOffMain(JobContext context, RuntimeException rejection) {
        if (scheduler.isMainThread() || context.terminal.get() || context.completionTask == null) return;
        SkriptBridge.ReloadHandle handle = context.handle;
        if (handle == null) return;
        try {
            if (!handle.completion().isDone()) return;
        } catch (Throwable failure) {
            recordDeferredFailure(context, failure);
            return;
        }
        // onReloadComplete published completionTask only after the handle
        // fired. CAS arbitration with any already-running main task happens in
        // rejectCompletionOffMain/completeAfterReload; no main-only work runs here.
        rejectCompletionOffMain(context, rejection);
    }

    private void closeOnMain(JobContext context) {
        if (!scheduler.isMainThread() || context.terminal.get()) return;
        cancelScheduled(context);
        closeCapture(context);

        SkriptBridge.ReloadHandle handle = context.handle;
        if (handle != null) {
            try {
                // This is intentionally main-thread cancellation, not the
                // cooperative off-main timeout path.
                handle.cancel();
            } catch (Throwable failure) {
                recordDeferredFailure(context, failure);
            }
        }

        if (context.phase == Phase.SCHEDULED) {
            failNotStarted(context);
            return;
        }
        if (context.phase == Phase.STARTED && handle != null) {
            try {
                if (handle.completion().isDone() && context.completionTask != null) {
                    // Cancellation can skip verification. Drain an already
                    // terminated report now; never manufacture one for live work.
                    context.completionTask.run();
                }
            } catch (Throwable failure) {
                recordDeferredFailure(context, failure);
            }
        } else if (context.phase == Phase.STARTED && context.startCallFinished && handle == null) {
            failReloadStart(context, new IllegalStateException("Skript reload start did not return a handle"));
        }
    }

    private void cancelScheduled(JobContext context) {
        for (PluginScheduler.Handle handle : context.scheduledHandles) {
            try {
                handle.cancel();
            } catch (Throwable ignored) {
                // Cancellation is best effort; terminal arbitration still
                // prevents a late task from posting a second result.
            }
        }
    }

    private void track(JobContext context, PluginScheduler.Handle handle, boolean cancelOnClose) {
        if (handle == null) return;
        if (cancelOnClose) context.scheduledHandles.add(handle);
        if (context.terminal.get() || (cancelOnClose && closed.get())) {
            try {
                handle.cancel();
            } catch (Throwable ignored) {
                // A late handle must not escape the scheduler callback and
                // bypass the context's terminal arbitration.
            }
        }
    }

    private void stopCapture(JobContext context) {
        ConsoleCapture capture = context.capture;
        if (capture != null && context.captureStopped.compareAndSet(false, true)) {
            capture.stop();
        }
    }

    private void closeCapture(JobContext context) {
        ConsoleCapture capture = context.capture;
        if (capture != null && context.captureClosed.compareAndSet(false, true)) {
            try {
                capture.close();
            } catch (Throwable failure) {
                // Capture cleanup must not replace the job's terminal exit.
                logger.log(Level.WARNING, "Could not close sync console capture", failure);
            }
        }
    }

    // ── result and state ─────────────────────────────────────────────

    private ApiTypes.SyncResult buildResult(
            JobContext context,
            SkriptBridge.ReloadReport report,
            List<SkriptBridge.Diagnostic> diagnostics,
            FileSyncer.Result files
    ) {
        ApiTypes.SyncResult result = new ApiTypes.SyncResult();
        result.startedAt = context.startedAt;
        result.finishedAt = clock.millis();
        result.durationMs = Math.max(0, result.finishedAt - result.startedAt);
        result.mcVersion = context.info.mcVersion;
        result.skriptVersion = context.info.skriptVersion;
        result.pluginVersion = context.info.pluginVersion;
        result.registeredCommands = context.registeredCommands;
        result.reloaded = report != null && report.reloaded();
        result.fullReload = context.plan.fullReload() || (report != null && report.fullReload());

        for (SkriptBridge.Diagnostic diagnostic : diagnostics) {
            ApiTypes.Diagnostic out = new ApiTypes.Diagnostic(
                    diagnostic.path(), diagnostic.line(), diagnostic.severity(), diagnostic.message());
            if ("error".equals(diagnostic.severity())) result.errors.add(out);
            else result.warnings.add(out);
        }

        Set<String> written = new LinkedHashSet<>(files == null ? List.of() : files.written());
        Set<String> backedUp = new LinkedHashSet<>(files == null ? List.of() : files.backedUp());
        Set<String> errorPaths = new LinkedHashSet<>();
        for (ApiTypes.Diagnostic error : result.errors) {
            if (error.path != null) errorPaths.add(error.path);
        }

        for (ApiTypes.FileEntry remote : context.snapshot.files) {
            ApiTypes.ScriptResult script = new ApiTypes.ScriptResult();
            script.path = remote.path;
            if (errorPaths.contains(remote.path)) {
                script.status = "failed";
                script.message = "Skript reported an error in this file.";
            } else if (backedUp.contains(remote.path)) {
                script.status = "backed_up";
                script.message = "A local edit was copied to the EvosLabs backup folder before the workspace version was written.";
            } else if (written.contains(remote.path)) {
                script.status = result.reloaded ? "loaded" : "written";
            } else if (context.plan.reload().contains(remote.path)) {
                script.status = result.reloaded ? "loaded" : "written";
            } else {
                script.status = "unchanged";
            }
            result.scripts.add(script);
        }
        if (files != null) {
            for (String removed : files.deleted()) {
                result.scripts.add(new ApiTypes.ScriptResult(removed, "removed"));
            }
        }

        result.ok = result.errors.isEmpty();
        return result;
    }

    private void updateState(
            JobContext context,
            SkriptBridge.ReloadReport report,
            ApiTypes.SyncResult result
    ) {
        SyncState state = context.state;
        state.projectId = context.projectId;
        state.skriptVersion = context.info.skriptVersion;

        ErrorSummary summary = context.finalErrorSummary != null
                ? context.finalErrorSummary
                : ErrorSummary.from(result.errors);
        Set<String> errorPaths = summary.errorPaths();
        boolean unattributedError = summary.unattributedError();

        for (ApiTypes.FileEntry remote : context.snapshot.files) {
            SyncState.FileState file = state.ensure(remote.path);
            file.writtenHash = remote.sha256;
            file.revision = remote.revision;
            boolean clean = !errorPaths.contains(remote.path) && !unattributedError;
            boolean loaded = report != null && report.loadedAfter().contains(remote.path);
            if (report != null && clean && loaded) {
                file.loadedHash = remote.sha256;
                file.status = "loaded";
            } else if (report == null) {
                file.status = "written";
            } else {
                file.status = "failed";
            }
        }
        for (String removed : context.plan.delete()) state.forget(removed);
    }

    private ApiTypes.SyncResult failureResult(JobContext context, String message) {
        ApiTypes.SyncResult result = new ApiTypes.SyncResult();
        result.startedAt = context.startedAt;
        result.finishedAt = clock.millis();
        result.durationMs = Math.max(0, result.finishedAt - result.startedAt);
        result.mcVersion = context.info == null ? null : context.info.mcVersion;
        result.skriptVersion = context.info == null ? null : context.info.skriptVersion;
        result.pluginVersion = context.info == null ? null : context.info.pluginVersion;
        result.ok = false;
        result.errors.add(new ApiTypes.Diagnostic(null, null, "error", message));
        return result;
    }

    private static boolean hasErrorMessage(ApiTypes.SyncResult result, String message) {
        for (ApiTypes.Diagnostic diagnostic : result.errors) {
            if ("error".equals(diagnostic.severity) && message.equals(diagnostic.message)) return true;
        }
        return false;
    }

    private static List<String> failureMessages(JobContext context, Throwable deferredFailure) {
        Set<String> messages = new LinkedHashSet<>();
        if (context.completionFailure != null) {
            messages.add("Skript reload failed: " + describe(context.completionFailure));
        }
        if (deferredFailure != null) {
            messages.add("Skript reload failed: " + describe(deferredFailure));
        }
        return List.copyOf(messages);
    }

    private static boolean hasTimeoutDiagnostic(ApiTypes.SyncResult result) {
        for (ApiTypes.Diagnostic diagnostic : result.errors) {
            if (isTimeoutDiagnostic(diagnostic)) return true;
        }
        return false;
    }

    private static boolean isTimeoutDiagnostic(ApiTypes.Diagnostic diagnostic) {
        return diagnostic.path == null
                && diagnostic.line == null
                && "error".equals(diagnostic.severity)
                && diagnostic.message != null
                && diagnostic.message.toLowerCase(Locale.ROOT).contains("timed out");
    }

    private static void boundDiagnostics(
            ApiTypes.SyncResult result,
            List<String> terminalFailureMessages,
            boolean timedOut
    ) {
        // Bound the payload to fit API payload limits. Every direct
        // completion/deferred failure and timeout reserves a slot so truncation
        // cannot erase a terminal reason. ErrorSummary was captured in full.
        if (result.errors.size() > 200) {
            List<ApiTypes.Diagnostic> terminal = new ArrayList<>();
            for (String message : terminalFailureMessages) {
                for (ApiTypes.Diagnostic diagnostic : result.errors) {
                    if (message.equals(diagnostic.message)) {
                        terminal.add(diagnostic);
                        break;
                    }
                }
            }
            if (timedOut) {
                for (ApiTypes.Diagnostic diagnostic : result.errors) {
                    if (isTimeoutDiagnostic(diagnostic) && !terminal.contains(diagnostic)) {
                        terminal.add(diagnostic);
                        break;
                    }
                }
            }
            if (terminal.isEmpty()) {
                result.errors = new ArrayList<>(result.errors.subList(0, 200));
            } else {
                List<ApiTypes.Diagnostic> ordinary = new ArrayList<>();
                for (ApiTypes.Diagnostic diagnostic : result.errors) {
                    boolean terminalFailure = terminalFailureMessages.contains(diagnostic.message);
                    if (!terminalFailure && !(timedOut && isTimeoutDiagnostic(diagnostic))) {
                        ordinary.add(diagnostic);
                    }
                }
                int ordinaryLimit = Math.max(0, 200 - terminal.size());
                result.errors = new ArrayList<>(ordinary.subList(0, Math.min(ordinaryLimit, ordinary.size())));
                result.errors.addAll(terminal);
            }
        }
        if (result.warnings.size() > 200) {
            result.warnings = new ArrayList<>(result.warnings.subList(0, 200));
        }
    }

    // ── helpers ──────────────────────────────────────────────────────

    /** Once-only arbitration for one actual callback or one rejection handler. */
    private static final class ExecutionClaim implements Runnable {
        private final Runnable task;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private ExecutionClaim(Runnable task) {
            this.task = task;
        }

        @Override
        public void run() {
            runIfFirst(task);
        }

        private void runIfFirst(Runnable callback) {
            if (claimed.compareAndSet(false, true)) callback.run();
        }
    }

    /** Rejection handling never consumes the actual callback's execution claim. */
    private static void runRejection(Runnable handler) {
        new ExecutionClaim(handler).run();
    }

    /** Tracks the complete callback, including snapshot/files/fileSyncer I/O. */
    private void runPreparation(JobContext context, Runnable callback) {
        synchronized (context.lock) {
            if (context.terminal.get() || context.phase != Phase.SCHEDULED
                    || context.closeRequested || closed.get() || context.timedOut.get()
                    || context.deferredTerminal != null) {
                return;
            }
            context.preparationInFlight++;
        }
        try {
            callback.run();
        } finally {
            endPreparation(context);
        }
    }

    private void endPreparation(JobContext context) {
        TerminalRequest retry = null;
        boolean failClose = false;
        synchronized (context.lock) {
            if (context.preparationInFlight > 0) context.preparationInFlight--;
            if (context.preparationInFlight == 0
                    && !context.terminal.get()
                    && context.phase == Phase.SCHEDULED) {
                retry = context.deferredTerminal;
                failClose = context.closeRequested && retry == null;
            }
        }
        if (retry == null && !failClose) return;
        // A reserved handoff is not allowed to finalize ahead of the active
        // job. Promotion or the active finalizer retains drain ownership until
        // this context becomes active; STARTED work is owned by its handle.
        if (!isActive(context)) return;
        if (retry != null) {
            finishOnce(context, retry.result(), retry.report(), retry.updateState());
        } else {
            failNotStarted(context);
        }
    }

    private boolean isActive(JobContext context) {
        synchronized (lifecycleLock) {
            return active == context;
        }
    }

    private boolean preparationActive(JobContext context) {
        if (context.terminal.get() || context.phase != Phase.SCHEDULED
                || closed.get() || context.timedOut.get()
                || context.deferredTerminal != null) return false;
        if (deadlineReached(context)) {
            onTimeout(context);
            return false;
        }
        return true;
    }

    private boolean canPrepareLocked(JobContext context) {
        return !context.terminal.get()
                && context.phase == Phase.SCHEDULED
                && !closed.get()
                && !context.timedOut.get()
                && context.deferredTerminal == null
                && !deadlineReached(context);
    }

    private boolean deadlineReached(JobContext context) {
        return context.deadline != Long.MAX_VALUE && clock.millis() >= context.deadline;
    }

    private void submitMain(JobContext context, Runnable task, boolean cancelOnClose) {
        if (context.terminal.get() || context.deferredTerminal != null) return;
        if (closed.get() && context.phase == Phase.SCHEDULED) {
            failNotStarted(context);
            return;
        }
        ExecutionClaim execution = new ExecutionClaim(task);
        try {
            PluginScheduler.Handle handle = scheduler.runOnMain(execution);
            track(context, handle, cancelOnClose);
        } catch (RuntimeException rejection) {
            if (scheduler.isMainThread()) {
                execution.run();
            } else {
                // Main-only work never moves to this worker. Rejection handling
                // is independent, so a queued main callback remains eligible
                // unless terminal arbitration has already finished the job.
                runRejection(() -> failPreparation(context, rejection));
            }
        }
    }

    private void submitAsync(JobContext context, Runnable task, boolean cancelOnClose) {
        if (context.terminal.get() || context.deferredTerminal != null) return;
        if (closed.get() && context.phase == Phase.SCHEDULED) {
            failNotStarted(context);
            return;
        }
        ExecutionClaim execution = new ExecutionClaim(task);
        try {
            PluginScheduler.Handle handle = scheduler.runAsync(execution);
            track(context, handle, cancelOnClose);
        } catch (RuntimeException rejection) {
            if (!scheduler.isMainThread()) {
                // Async preparation/state work may continue on this worker.
                execution.run();
            } else {
                // Never move HTTP/file preparation onto the server thread just
                // because async submission was rejected.
                runRejection(() -> failPreparation(context, rejection));
            }
        }
    }

    private Map<String, String> diskHashes(Path managedRoot, Set<String> paths) {
        Map<String, String> hashes = new LinkedHashMap<>();
        for (String path : paths) {
            try {
                Path file = PathGuard.resolve(managedRoot, path);
                if (Files.isRegularFile(file)) {
                    hashes.put(path, com.evoslabs.plugin.util.Hashing.sha256(file));
                }
            } catch (IOException ignored) {
                // An unsafe or unreadable path is treated as missing; the
                // planner will write it or report the failure.
            }
        }
        return hashes;
    }

    private List<SkriptBridge.Diagnostic> dedupe(List<SkriptBridge.Diagnostic> diagnostics) {
        Set<String> seen = new LinkedHashSet<>();
        List<SkriptBridge.Diagnostic> out = new ArrayList<>();
        for (SkriptBridge.Diagnostic diagnostic : diagnostics) {
            String key = diagnostic.severity() + "|" + diagnostic.path() + "|"
                    + diagnostic.line() + "|" + normalize(diagnostic.message());
            if (seen.add(key)) out.add(diagnostic);
        }
        return out;
    }

    private String normalize(String message) {
        return message == null ? "" : message.replaceAll("^\\[Skript]\\s*", "").trim();
    }

    private static long saturatedAdd(long left, long right) {
        long result = left + right;
        return result < left ? Long.MAX_VALUE : result;
    }

    private static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static String describe(Throwable throwable) {
        Throwable cause = unwrap(throwable);
        if (cause == null) return "unknown failure";
        return cause.getClass().getSimpleName()
                + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
    }

    private static ApiTypes.ServerInfo emptyInfo() {
        ApiTypes.ServerInfo info = new ApiTypes.ServerInfo();
        info.addons = List.of();
        return info;
    }

    /**
     * Task 6 reflection compatibility only. Production completion uses
     * scheduleCompletionForContext and never leaves an off-main rejection in
     * an unobserved dependent future. This legacy signature remains so the
     * independently reviewed Task 6 characterization test stays unchanged.
     */
    @Deprecated
    static void scheduleCompletion(
            PluginScheduler scheduler,
            Runnable completionTask,
            boolean modern,
            long legacyDelayMs
    ) {
        try {
            if (modern) scheduler.runOnMain(completionTask);
            else scheduler.runOnMainLater(completionTask, legacyDelayMs);
        } catch (RuntimeException rejection) {
            if (scheduler.isMainThread()) completionTask.run();
            else throw rejection;
        }
    }

    /** Injectable bridge boundary; production uses the factory in openBridge. */
    @FunctionalInterface
    public interface BridgeProvider {
        BridgeSession open(PluginSettings settings) throws Exception;
    }

    /** A resolved bridge and its managed root, or a validation failure. */
    public record BridgeSession(SkriptBridge bridge, Path managedRoot, String failureMessage) {
        public BridgeSession(SkriptBridge bridge, Path managedRoot) {
            this(bridge, managedRoot, null);
        }

        public static BridgeSession failure(String message) {
            return new BridgeSession(null, null, message);
        }
    }

    /** First terminal request retained while accepted preparation drains. */
    private record TerminalRequest(
            ApiTypes.SyncResult result,
            SkriptBridge.ReloadReport report,
            boolean updateState
    ) {
    }

    /** Complete state-affecting diagnostics captured before payload truncation. */
    private record ErrorSummary(Set<String> errorPaths, boolean unattributedError) {
        private ErrorSummary {
            errorPaths = Set.copyOf(errorPaths);
        }

        private static ErrorSummary from(List<ApiTypes.Diagnostic> diagnostics) {
            Set<String> errorPaths = new LinkedHashSet<>();
            boolean unattributedError = false;
            for (ApiTypes.Diagnostic diagnostic : diagnostics) {
                if (!"error".equals(diagnostic.severity)) continue;
                if (diagnostic.path == null) unattributedError = true;
                else errorPaths.add(diagnostic.path);
            }
            return new ErrorSummary(errorPaths, unattributedError);
        }
    }

    private enum Phase {
        SCHEDULED,
        STARTED,
        FINALIZING,
        TERMINATED
    }

    /** All mutable lifecycle and work state belonging to one accepted claim. */
    private static final class JobContext {
        final String projectId;
        final ApiTypes.JobRef job;
        final String token;
        final long claimedAt;
        final AtomicBoolean terminal = new AtomicBoolean();
        final AtomicBoolean timedOut = new AtomicBoolean();
        final AtomicBoolean timeoutDiagnosticAdded = new AtomicBoolean();
        final AtomicBoolean completionTaskRan = new AtomicBoolean();
        final AtomicBoolean captureStopped = new AtomicBoolean();
        final AtomicBoolean captureClosed = new AtomicBoolean();
        final AtomicBoolean finalizerStarted = new AtomicBoolean();
        final AtomicBoolean postAttempted = new AtomicBoolean();
        final CompletableFuture<Void> terminated = new CompletableFuture<>();
        final Set<PluginScheduler.Handle> scheduledHandles = ConcurrentHashMap.newKeySet();
        final Object lock = new Object();

        /* Guarded by lock. */
        // The initial slot is the accepted claim's fingerprint capture.
        int preparationInFlight = 1;

        // Written under lock; volatile for late-callback suppression checks.
        volatile TerminalRequest deferredTerminal;
        volatile boolean claimCaptureComplete;
        volatile Phase phase = Phase.SCHEDULED;
        volatile long startedAt;
        volatile long deadline = Long.MAX_VALUE;
        volatile long timeoutMs;
        volatile ApiTypes.ServerInfo info;
        volatile Throwable claimFailure;
        volatile Throwable deferredFailure;
        volatile boolean closeRequested;
        volatile boolean startCallFinished;

        volatile SkriptBridge bridge;
        volatile Path managedRoot;
        volatile String bridgeFailure;
        volatile SkriptBridge.ReloadHandle handle;
        volatile ConsoleCapture capture;
        volatile ApiTypes.Snapshot snapshot;
        volatile SyncState state;
        volatile List<String> allManaged = List.of();
        volatile Map<String, String> diskHashes = Map.of();
        volatile Set<String> loadedPaths;
        volatile SyncPlanner.Plan plan;
        volatile FileSyncer.Result files;
        volatile SkriptBridge.ReloadReport completionReport;
        volatile Throwable completionFailure;
        volatile List<String> registeredCommands;
        volatile Runnable completionTask;
        volatile ApiTypes.SyncResult finalResult;
        volatile SkriptBridge.ReloadReport finalReport;
        volatile ErrorSummary finalErrorSummary;
        volatile boolean updateStateOnFinalize;

        JobContext(String projectId, ApiTypes.JobRef job, String token, long claimedAt) {
            this.projectId = projectId;
            this.job = job;
            this.token = token;
            this.claimedAt = claimedAt;
            this.startedAt = claimedAt;
        }
    }
}
