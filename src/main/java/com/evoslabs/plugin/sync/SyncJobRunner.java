package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.EvosLabsPlugin;
import com.evoslabs.plugin.api.ApiException;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * Runs one claimed sync job.
 *
 * Threading: all Bukkit/Skript calls happen on the server thread; HTTP, hashing
 * and file writes happen on an async task. The reload is scheduled on the
 * server thread, and the result is finalized one short window later so errors
 * raised by `on load` handlers are included.
 */
public final class SyncJobRunner implements JobRunner {

    private final EvosLabsPlugin plugin;
    private final PluginScheduler scheduler;
    private final Supplier<PluginSettings> settings;
    private final ServerTokenStore tokenStore;
    private final SyncStateStore stateStore;
    private final Supplier<EvosApiClient> api;
    private final Path backupRoot;
    private final FileSyncer fileSyncer = new FileSyncer();
    private final AtomicBoolean running = new AtomicBoolean();

    public SyncJobRunner(
            EvosLabsPlugin plugin,
            PluginScheduler scheduler,
            Supplier<PluginSettings> settings,
            ServerTokenStore tokenStore,
            SyncStateStore stateStore,
            Supplier<EvosApiClient> api,
            Path backupRoot
    ) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.settings = settings;
        this.tokenStore = tokenStore;
        this.stateStore = stateStore;
        this.api = api;
        this.backupRoot = backupRoot;
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    /** Called on the server thread when a poll returns a job. */
    @Override
    public RunResult run(String projectId, ApiTypes.JobRef job, String token) {
        if (!running.compareAndSet(false, true)) {
            plugin.getLogger().info("A sync is already running; ignoring job " + job.id);
            return RunResult.BUSY;
        }
        ApiTypes.ServerInfo info = ServerFingerprint.capture(
                settings.get().serverName(),
                plugin.getDescription().getVersion()
        );
        scheduler.runAsync(() -> {
            try {
                execute(projectId, job, info);
            } catch (Throwable throwable) {
                plugin.getLogger().log(Level.WARNING, "EvosLabs sync job failed", throwable);
                ApiTypes.SyncResult result = failureResult(
                        info, System.currentTimeMillis(),
                        "The plugin could not complete the sync: " + throwable.getMessage());
                finish(projectId, job, info, result, null);
            }
        });
        return RunResult.ACCEPTED;
    }

    @Override
    public CompletableFuture<Void> close() {
        return CompletableFuture.completedFuture(null);
    }

    // ── execution ─────────────────────────────────────────────────────

    private void execute(String projectId, ApiTypes.JobRef job, ApiTypes.ServerInfo info) throws Exception {
        long startedAt = System.currentTimeMillis();
        String token = tokenStore.read().orElse(null);
        if (token == null) {
            plugin.getLogger().warning("A sync job was claimed but no server token exists; ignoring it.");
            running.set(false);
            return;
        }

        SkriptContext skript = SkriptContext.detect();
        if (!skript.available()) {
            ApiTypes.SyncResult result = failureResult(
                    info, startedAt, "Skript is not installed on this server, so nothing can be loaded.");
            finish(projectId, job, info, result, null);
            return;
        }

        Path managedRoot;
        try {
            managedRoot = skript.managedRoot(settings.get().scriptsFolder());
        } catch (IOException exception) {
            ApiTypes.SyncResult result = failureResult(info, startedAt,
                    "The EvosLabs scripts folder could not be created: " + exception.getMessage());
            finish(projectId, job, info, result, null);
            return;
        }
        if (managedRoot == null) {
            ApiTypes.SyncResult result = failureResult(info, startedAt,
                    "Skript's scripts folder is not available.");
            finish(projectId, job, info, result, null);
            return;
        }
        SkriptBridge bridge;
        try {
            bridge = SkriptBridgeFactory.create(skript, managedRoot, scheduler).orElse(null);
        } catch (UnsupportedSkriptException exception) {
            ApiTypes.SyncResult result = failureResult(info, startedAt,
                    "Skript is installed but its API is unsupported: " + exception.getMessage());
            finish(projectId, job, info, result, null);
            return;
        }
        if (bridge == null) {
            ApiTypes.SyncResult result = failureResult(
                    info, startedAt, "Skript is not installed on this server, so nothing can be loaded.");
            finish(projectId, job, info, result, null);
            return;
        }

        ApiTypes.Snapshot snapshot = api.get().snapshot(token);
        SyncState state = stateStore.load();
        if (state.projectId == null) state.projectId = projectId;

        // A relink to a different project keeps the old state entries so the
        // planner unloads and deletes the previous project's managed files.
        Set<String> allManaged = new LinkedHashSet<>();
        for (ApiTypes.FileEntry file : snapshot.files) allManaged.add(file.path);
        allManaged.addAll(state.files.keySet());

        Map<String, String> diskHashes = diskHashes(managedRoot, allManaged);
        Set<String> loaded = onMainThread(() -> bridge.loadedManagedPaths(List.copyOf(allManaged)));
        SyncPlanner.Plan plan = SyncPlanner.plan(
                snapshot,
                state,
                diskHashes,
                loaded,
                info.skriptVersion,
                job.fullReload
        );

        List<ApiTypes.FileContent> fetched = List.of();
        if (!plan.write().isEmpty()) {
            List<String> paths = plan.write().stream().map(file -> file.path).toList();
            fetched = api.get().files(token, snapshot.snapshotId, paths);
            Map<String, ApiTypes.FileContent> byPath = new LinkedHashMap<>();
            for (ApiTypes.FileContent file : fetched) byPath.put(file.path, file);
            for (ApiTypes.FileEntry expected : plan.write()) {
                ApiTypes.FileContent actual = byPath.get(expected.path);
                if (actual == null || !expected.sha256.equals(actual.sha256)) {
                    ApiTypes.SyncResult result = failureResult(info, startedAt,
                            "The project changed while it was being synced. No scripts were reloaded; retry.");
                    finish(projectId, job, info, result, null);
                    return;
                }
            }
        }

        FileSyncer.Result files = fileSyncer.apply(
                managedRoot,
                backupRoot,
                fetched,
                plan.delete(),
                plan.backups()
        );

        Context context = new Context(
                projectId, job, info, bridge, managedRoot, snapshot, state, plan,
                List.copyOf(allManaged), startedAt, token
        );

        if (!settings.get().autoReload()
                || (plan.reload().isEmpty() && plan.unload().isEmpty())) {
            // Nothing to load (or reloading is disabled): report the write
            // result without touching Skript.
            complete(context, null, null, files);
            return;
        }

        ConsoleCapture capture = new ConsoleCapture();
        SkriptBridge.ReloadHandle handle;
        try {
            handle = onMainThread(() -> {
                capture.start();
                return bridge.reload(new SkriptBridge.ReloadRequest(
                        List.copyOf(plan.reload()),
                        List.copyOf(plan.unload()),
                        List.copyOf(allManaged),
                        plan.fullReload(),
                        settings.get().verifyWindowMs()
                ));
            });
        } catch (Throwable throwable) {
            capture.stop();
            ApiTypes.SyncResult result = failureResult(info, startedAt,
                    "Skript reload failed: " + throwable.getMessage());
            finish(projectId, job, info, result, null);
            return;
        }
        handle.completion().whenComplete((report, throwable) -> {
            Runnable completionTask = () -> {
                if (throwable != null) {
                    capture.stop();
                    ApiTypes.SyncResult result = failureResult(info, startedAt,
                            "Skript reload failed: " + throwable.getMessage());
                    finish(projectId, job, info, result, null);
                    return;
                }
                try {
                    complete(context, report, capture, files);
                } catch (Throwable failure) {
                    plugin.getLogger().log(
                            Level.WARNING, "Failed to finish the EvosLabs sync", failure);
                    running.set(false);
                }
            };
            boolean modern = bridge.modernApi();
            long legacyDelay = modern ? 0L : settings.get().verifyWindowMs();
            scheduleCompletion(scheduler, completionTask, modern, legacyDelay);
        });
    }

    // ── result ────────────────────────────────────────────────────────

    private void complete(
            Context context,
            SkriptBridge.ReloadReport report,
            ConsoleCapture capture,
            FileSyncer.Result files
    ) {
        List<SkriptBridge.Diagnostic> diagnostics = new ArrayList<>();
        if (report != null) diagnostics.addAll(report.diagnostics());
        if (capture != null) {
            capture.stop();
            diagnostics.addAll(ConsoleDiagnostics.from(
                    capture.lines(),
                    context.allManaged,
                    context.managedRoot
            ));
        }
        diagnostics = dedupe(diagnostics);

        Set<String> errorPaths = new LinkedHashSet<>();
        boolean unattributedError = false;
        for (SkriptBridge.Diagnostic diagnostic : diagnostics) {
            if (!"error".equals(diagnostic.severity())) continue;
            if (diagnostic.path() == null) unattributedError = true;
            else errorPaths.add(diagnostic.path());
        }

        ApiTypes.SyncResult result = buildResult(context, report, diagnostics, files);
        finish(context.projectId, context.job, context.info, result, context, report, errorPaths, unattributedError);
    }

    private ApiTypes.SyncResult buildResult(
            Context context,
            SkriptBridge.ReloadReport report,
            List<SkriptBridge.Diagnostic> diagnostics,
            FileSyncer.Result files
    ) {
        ApiTypes.SyncResult result = new ApiTypes.SyncResult();
        result.startedAt = context.startedAt;
        result.finishedAt = System.currentTimeMillis();
        result.durationMs = Math.max(0, result.finishedAt - result.startedAt);
        result.mcVersion = context.info.mcVersion;
        result.skriptVersion = context.info.skriptVersion;
        result.pluginVersion = context.info.pluginVersion;
        result.reloaded = report != null && report.reloaded();
        result.fullReload = context.plan.fullReload() || (report != null && report.fullReload());

        for (SkriptBridge.Diagnostic diagnostic : diagnostics) {
            ApiTypes.Diagnostic out = new ApiTypes.Diagnostic(
                    diagnostic.path(), diagnostic.line(), diagnostic.severity(), diagnostic.message());
            if ("error".equals(diagnostic.severity())) result.errors.add(out);
            else result.warnings.add(out);
        }
        // Bound the payload; Firestore documents are capped at 1 MB.
        if (result.errors.size() > 200) result.errors = new ArrayList<>(result.errors.subList(0, 200));
        if (result.warnings.size() > 200) result.warnings = new ArrayList<>(result.warnings.subList(0, 200));

        Set<String> written = new LinkedHashSet<>(files.written());
        Set<String> backedUp = new LinkedHashSet<>(files.backedUp());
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
        for (String removed : files.deleted()) {
            result.scripts.add(new ApiTypes.ScriptResult(removed, "removed"));
        }

        result.ok = result.errors.isEmpty();
        return result;
    }

    /**
     * Update state and post the result. The loaded hash only advances for a
     * file with no reported error — that is what makes a failed script retry
     * on the next sync while its clean neighbours are left alone.
     */
    private void finish(
            String projectId,
            ApiTypes.JobRef job,
            ApiTypes.ServerInfo info,
            ApiTypes.SyncResult result,
            Context context
    ) {
        finish(projectId, job, info, result, context, null, Set.of(), false);
    }

    private void finish(
            String projectId,
            ApiTypes.JobRef job,
            ApiTypes.ServerInfo info,
            ApiTypes.SyncResult result,
            Context context,
            SkriptBridge.ReloadReport report,
            Set<String> errorPaths,
            boolean unattributedError
    ) {
        String token = context != null ? context.token : tokenStore.read().orElse(null);
        scheduler.runAsync(() -> {
            try {
                if (context != null) {
                    updateState(context, report, errorPaths, unattributedError);
                    stateStore.save(context.state);
                }
                if (token != null) {
                    api.get().postResult(token, job.id, result);
                }
            } catch (ApiException exception) {
                plugin.getLogger().warning("Could not report the sync result: " + exception.getMessage());
            } catch (Exception exception) {
                plugin.getLogger().log(Level.WARNING, "Could not save or report the sync result", exception);
            } finally {
                running.set(false);
            }
        });
    }

    private void updateState(
            Context context,
            SkriptBridge.ReloadReport report,
            Set<String> errorPaths,
            boolean unattributedError
    ) {
        SyncState state = context.state;
        state.projectId = context.projectId;
        state.skriptVersion = context.info.skriptVersion;

        for (ApiTypes.FileEntry remote : context.snapshot.files) {
            SyncState.FileState file = state.ensure(remote.path);
            file.writtenHash = remote.sha256;
            file.revision = remote.revision;
            boolean clean = !errorPaths.contains(remote.path) && !unattributedError;
            boolean loaded = report != null
                    && (report.loadedAfter().contains(remote.path) || !context.bridge.modernApi());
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

    // ── helpers ───────────────────────────────────────────────────────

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
            if (scheduler.isMainThread()) {
                completionTask.run();
            } else {
                // Task 7 owns off-main terminal finalization. Do not run the
                // main-only completion task inline or swallow the rejection.
                throw rejection;
            }
        }
    }

    private <T> T onMainThread(Callable<T> task) throws Exception {
        if (scheduler.isMainThread()) return task.call();
        CompletableFuture<T> future = new CompletableFuture<>();
        scheduler.runOnMain(() -> {
            try {
                future.complete(task.call());
            } catch (Throwable throwable) {
                future.completeExceptionally(throwable);
            }
        });
        return future.get(15, TimeUnit.SECONDS);
    }

    private ApiTypes.SyncResult failureResult(
            ApiTypes.ServerInfo info,
            long startedAt,
            String message
    ) {
        ApiTypes.SyncResult result = new ApiTypes.SyncResult();
        result.startedAt = startedAt;
        result.finishedAt = System.currentTimeMillis();
        result.durationMs = Math.max(0, result.finishedAt - result.startedAt);
        result.mcVersion = info.mcVersion;
        result.skriptVersion = info.skriptVersion;
        result.pluginVersion = info.pluginVersion;
        result.ok = false;
        result.errors.add(new ApiTypes.Diagnostic(null, null, "error", message));
        return result;
    }

    private static final class Context {
        final String projectId;
        final ApiTypes.JobRef job;
        final ApiTypes.ServerInfo info;
        final SkriptBridge bridge;
        final Path managedRoot;
        final ApiTypes.Snapshot snapshot;
        final SyncState state;
        final SyncPlanner.Plan plan;
        final List<String> allManaged;
        final long startedAt;
        final String token;

        Context(
                String projectId,
                ApiTypes.JobRef job,
                ApiTypes.ServerInfo info,
                SkriptBridge bridge,
                Path managedRoot,
                ApiTypes.Snapshot snapshot,
                SyncState state,
                SyncPlanner.Plan plan,
                List<String> allManaged,
                long startedAt,
                String token
        ) {
            this.projectId = projectId;
            this.job = job;
            this.info = info;
            this.bridge = bridge;
            this.managedRoot = managedRoot;
            this.snapshot = snapshot;
            this.state = state;
            this.plan = plan;
            this.allManaged = allManaged;
            this.startedAt = startedAt;
            this.token = token;
        }
    }
}
