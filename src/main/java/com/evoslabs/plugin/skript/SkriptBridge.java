package com.evoslabs.plugin.skript;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Performs the actual Skript unload/load work, on the main thread only. */
public interface SkriptBridge {

    boolean available();

    String version();

    /**
     * The folder EvosLabs owns (`plugins/Skript/scripts/<folder>`), the root
     * every project path is resolved against. Not Skript's scripts folder:
     * `scripts/hello.sk` means `<managedRoot>/scripts/hello.sk`, and a loaded
     * script is matched by its path relative to this root.
     */
    Path managedRoot();

    /**
     * Managed paths Skript currently has loaded.
     *
     * Returns null when this Skript version cannot answer (the legacy path):
     * the planner then trusts the stored loaded hashes instead of reloading
     * every file.
     */
    Set<String> loadedManagedPaths(List<String> managedPaths);

    ReloadHandle reload(ReloadRequest request);

    interface ReloadHandle {
        CompletableFuture<ReloadReport> completion();

        void cancel();
    }

    /** True when the structured ScriptLoader API is available. */
    boolean modernApi();

    record ReloadRequest(
            List<String> changed,
            List<String> removed,
            List<String> allManaged,
            boolean fullReload,
            long verifyWindowMs
    ) {
    }

    record Diagnostic(String path, Integer line, String severity, String message) {
    }

    record ReloadReport(
            boolean reloaded,
            boolean fullReload,
            List<Diagnostic> diagnostics,
            Set<String> loadedAfter,
            /** False when Skript loaded asynchronously and the console had to
             *  be parsed instead of the thread-local log handler. */
            boolean structured
    ) {
    }
}
