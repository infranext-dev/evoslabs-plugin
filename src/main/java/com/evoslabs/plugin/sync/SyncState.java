package com.evoslabs.plugin.sync;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the plugin knows about the files it owns.
 *
 * `writtenHash` is the content currently on disk; `loadedHash` is the content
 * that last reloaded without an error attributed to it. Keeping them apart is
 * what makes a failed reload retry on the next sync instead of silently
 * counting as loaded.
 */
public final class SyncState {

    public int version = 1;
    public String projectId;
    public String skriptVersion;
    public Map<String, FileState> files = new LinkedHashMap<>();

    public static final class FileState {
        public String writtenHash;
        public String loadedHash;
        public int revision;
        public String status;
    }

    public FileState file(String path) {
        return files.get(path);
    }

    public FileState ensure(String path) {
        return files.computeIfAbsent(path, ignored -> new FileState());
    }

    public void forget(String path) {
        files.remove(path);
    }
}
