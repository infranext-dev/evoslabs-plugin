package com.evoslabs.plugin.skript;

import com.evoslabs.plugin.sync.PathGuard;

import java.nio.file.Path;

/**
 * Path arithmetic shared by the two Skript bridges.
 *
 * Two roots exist and they are not interchangeable: Skript's scripts folder
 * (`/sk reload` resolves names against it) and the folder EvosLabs owns
 * inside it (every project path is relative to that one).
 */
public final class SkriptPaths {

    private SkriptPaths() {
    }

    /** Project path (`scripts/hello.sk`) for a file under the managed root. */
    public static String relative(Path managedRoot, Path file) {
        return PathGuard.relativize(managedRoot, file);
    }

    /**
     * The name `/sk reload` expects: `scripts/hello.sk` in the workspace is
     * `evoslabs/scripts/hello.sk` on the server.
     */
    public static String skriptName(Path scriptsRoot, Path managedRoot, String projectPath) {
        if (scriptsRoot == null || managedRoot == null) return projectPath;
        Path scripts = scriptsRoot.toAbsolutePath().normalize();
        Path file = managedRoot.toAbsolutePath().normalize().resolve(projectPath).normalize();
        if (!file.startsWith(scripts)) return projectPath;
        return scripts.relativize(file).toString().replace('\\', '/');
    }
}
