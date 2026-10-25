package com.evoslabs.plugin.sync;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Defense in depth for every path that reaches the filesystem.
 *
 * The backend validates project paths, but the plugin is the process that
 * writes them, so it re-checks: no absolute paths, no `..`, no backslashes,
 * and the resolved file must stay under the EvosLabs folder.
 */
public final class PathGuard {

    private PathGuard() {
    }

    public static Path resolve(Path root, String path) throws IOException {
        if (path == null || path.isBlank()) {
            throw new IOException("empty project path");
        }
        if (path.startsWith("/") || path.startsWith("\\") || path.contains("\\") || path.contains("..")) {
            throw new IOException("unsafe project path: " + path);
        }
        for (String segment : path.split("/")) {
            if (segment.isBlank() || segment.equals(".")) {
                throw new IOException("unsafe project path: " + path);
            }
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(path).normalize();
        if (!resolved.startsWith(normalizedRoot) || resolved.equals(normalizedRoot)) {
            throw new IOException("project path escapes the EvosLabs folder: " + path);
        }
        return resolved;
    }

    /** Project-relative path with forward slashes, or null when outside root. */
    public static String relativize(Path root, Path file) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalizedFile = file.toAbsolutePath().normalize();
        if (!normalizedFile.startsWith(normalizedRoot)) return null;
        return normalizedRoot.relativize(normalizedFile).toString().replace('\\', '/');
    }
}
