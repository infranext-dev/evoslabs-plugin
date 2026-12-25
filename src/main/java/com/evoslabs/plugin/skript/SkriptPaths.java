package com.evoslabs.plugin.skript;

import com.evoslabs.plugin.sync.PathGuard;

import java.nio.file.Path;

/**
 * Path arithmetic for the folder EvosLabs owns under Skript's scripts folder.
 */
public final class SkriptPaths {

    private SkriptPaths() {
    }

    /** Project path (`scripts/hello.sk`) for a file under the managed root. */
    public static String relative(Path managedRoot, Path file) {
        return PathGuard.relativize(managedRoot, file);
    }
}
