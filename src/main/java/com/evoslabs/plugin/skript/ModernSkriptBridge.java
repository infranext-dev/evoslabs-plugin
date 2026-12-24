package com.evoslabs.plugin.skript;

import com.evoslabs.plugin.util.PluginScheduler;
import ch.njol.skript.ScriptLoader;
import ch.njol.skript.ScriptLoader.ScriptInfo;
import ch.njol.skript.log.LogEntry;
import ch.njol.skript.log.RetainingLogHandler;
import ch.njol.skript.log.SkriptLogger;
import ch.njol.util.OpenCloseable;
import org.bukkit.Bukkit;
import org.skriptlang.skript.lang.script.Script;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * The Skript 2.11+ path: `ScriptLoader` unloads and loads exactly the scripts
 * we name — the same calls `/sk reload <script>` uses — and a retaining log
 * handler collects the errors with their file and line.
 *
 * When the server enables asynchronous script loading, Skript parses on its
 * own threads and the thread-local handler cannot see those records; the
 * caller then merges in the console capture instead.
 */
final class ModernSkriptBridge implements SkriptBridge {

    private static final long TIMEOUT_SECONDS = 60;

    private final SkriptContext context;
    private final Path managedRoot;
    private final PluginScheduler scheduler;

    ModernSkriptBridge(SkriptContext context, Path managedRoot, PluginScheduler scheduler) {
        this.context = context;
        this.managedRoot = managedRoot;
        this.scheduler = scheduler;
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
            for (Script script : ScriptLoader.getLoadedScripts()) {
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
    public ReloadReport reload(ReloadRequest request) {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Skript reload must run on the server thread");
        }
        Path root = managedRoot();
        if (root == null) {
            return new ReloadReport(false, false, List.of(), Set.of(), true);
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

        List<Diagnostic> diagnostics = new ArrayList<>();
        boolean reloaded = false;
        RetainingLogHandler handler = SkriptLogger.startRetainingLog();
        try {
            if (!unload.isEmpty()) {
                ScriptLoader.unloadScripts(unload);
                reloaded = true;
            }
            if (!files.isEmpty()) {
                CompletableFuture<ScriptInfo> future =
                        ScriptLoader.loadScripts(files, OpenCloseable.EMPTY);
                future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                reloaded = true;
            }
        } catch (Exception exception) {
            diagnostics.add(new Diagnostic(null, null, "error",
                    "Skript reload failed: " + describe(exception)));
        }

        Collection<LogEntry> entries = new ArrayList<>(handler.getLog());
        handler.stop();
        // Keep Skript's normal console output: a server admin who has not
        // opened the EvosLabs dashboard must still see every parse error.
        SkriptLogger.logAll(entries);
        diagnostics.addAll(toDiagnostics(entries, root));

        Set<String> loadedAfter = new LinkedHashSet<>();
        for (String path : request.allManaged()) {
            if (scriptFor(path) != null) loadedAfter.add(path);
        }

        return new ReloadReport(
                reloaded,
                request.fullReload(),
                dedupe(diagnostics),
                loadedAfter,
                !ScriptLoader.isAsync()
        );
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
            for (Script script : ScriptLoader.getLoadedScripts()) {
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

    private String describe(Exception exception) {
        if (exception instanceof java.util.concurrent.TimeoutException) {
            return "timed out after " + TIMEOUT_SECONDS + " seconds";
        }
        Throwable cause = exception.getCause() != null ? exception.getCause() : exception;
        return cause.getClass().getSimpleName()
                + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
    }
}
