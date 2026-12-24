package com.evoslabs.plugin.skript;

import com.evoslabs.plugin.util.PluginScheduler;
import ch.njol.skript.ScriptLoader;
import ch.njol.skript.ScriptLoader.ScriptInfo;
import ch.njol.skript.log.LogEntry;
import ch.njol.skript.log.RetainingLogHandler;
import ch.njol.skript.log.SkriptLogger;
import ch.njol.util.OpenCloseable;
import org.skriptlang.skript.lang.script.Script;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

/**
 * The Skript 2.11+ path: `ScriptLoader` unloads and loads exactly the scripts
 * we name — the same calls `/sk reload <script>` uses — and a retaining log
 * handler collects the errors with their file and line.
 *
 * When the server enables asynchronous script loading, Skript parses on its
 * own threads and the thread-local handler cannot see those records; the
 * caller then merges in the console capture instead. The handle completes after
 * load termination and main-thread verification. With asynchronous loading
 * disabled, Skript itself may still load synchronously on the calling thread.
 */
final class ModernSkriptBridge implements SkriptBridge {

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
    public boolean modernApi() {
        return true;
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
        ModernReloadHandle handle = new ModernReloadHandle(
                request, root, handler, new ArrayList<>(), !files.isEmpty());
        try {
            if (!unload.isEmpty()) {
                access.unloadScripts(unload);
                handle.reloaded = true;
            }
            if (!files.isEmpty()) {
                CompletableFuture<ScriptInfo> future =
                        access.loadScripts(files, OpenCloseable.EMPTY);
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
    private final class ModernReloadHandle implements ReloadHandle {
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
        private PluginScheduler.Handle verificationHandle;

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
                cleanupScheduled = true;
                verification = verificationHandle;
                verificationHandle = null;
            }
            if (verification != null) verification.cancel();
            if (!loadEnded) {
                try {
                    // Retention must not leak while the close future waits for
                    // actual Skript work. No result is manufactured here.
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
                finishOnMain();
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
                if (loadTerminated) return;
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
            if (finishDirect) finishOnMain();
            if (scheduleCleanup) scheduleMain(this::finishOnMain);
            if (scheduleVerification) scheduleVerification();
        }

        /** Main rejection runs inline; off-main rejection is only recorded. */
        private void scheduleMain(Runnable task) {
            try {
                scheduler.runOnMain(task);
            } catch (RuntimeException rejection) {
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
            PluginScheduler.Handle scheduled;
            try {
                scheduled = scheduler.runOnMainLater(
                        this::verificationDue, request.verifyWindowMs());
            } catch (RuntimeException rejection) {
                if (scheduler.isMainThread()) verificationDue();
                else onOffMainRejection(rejection);
                return;
            }
            PluginScheduler.Handle toCancel = null;
            boolean scheduleCleanup = false;
            synchronized (stateLock) {
                if (cancelled || completion.isDone()) {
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
                verificationHandle = null;
                if (completion.isDone()) return;
                cleanupScheduled = true;
            }
            finishOnMain();
        }

        private void finishOnMain() {
            if (!scheduler.isMainThread()) {
                scheduleMain(this::finishOnMain);
                return;
            }
            // Cancellation can enqueue cleanup before the worker's termination
            // submission. Apply the recorded state here, on main, before report
            // construction; never complete while the actual load is alive.
            if (!ensureTerminationProcessedOnMain()) return;
            if (!cleanupStarted.compareAndSet(false, true)) return;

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
            RetainingLogHandler handler = SkriptLogger.startRetainingLog();
            return new LogCapture() {
                @Override
                public Collection<LogEntry> getLog() {
                    return handler.getLog();
                }

                @Override
                public void stop() {
                    handler.stop();
                }
            };
        }

        @Override
        public void logAll(Collection<LogEntry> entries) {
            SkriptLogger.logAll(entries);
        }
    }
}
