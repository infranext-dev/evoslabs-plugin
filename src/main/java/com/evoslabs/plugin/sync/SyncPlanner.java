package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.api.ApiTypes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The deterministic heart of the sync.
 *
 * Inputs are content hashes only — never timestamps, never file names guessed
 * from output. The same inputs always produce the same plan, which is what
 * lets a retry after a failed reload touch only the scripts that still need it.
 */
public final class SyncPlanner {

    private SyncPlanner() {
    }

    public record Plan(
            List<ApiTypes.FileEntry> write,
            Set<String> reload,
            Set<String> unload,
            List<String> delete,
            List<String> unchanged,
            Set<String> backups,
            boolean fullReload
    ) {
        public boolean noOp() {
            return write.isEmpty() && reload.isEmpty() && delete.isEmpty();
        }
    }

    /**
     * @param loadedPaths paths Skript currently has loaded, or null when the
     *                    Skript version cannot answer (legacy command path).
     */
    public static Plan plan(
            ApiTypes.Snapshot snapshot,
            SyncState state,
            Map<String, String> diskHashes,
            Set<String> loadedPaths,
            String currentSkriptVersion,
            boolean forceFullReload
    ) {
        Map<String, SyncState.FileState> previous = state.files == null
                ? Map.of()
                : state.files;
        Map<String, ApiTypes.FileEntry> remote = new LinkedHashMap<>();
        for (ApiTypes.FileEntry file : snapshot.files) remote.put(file.path, file);

        List<ApiTypes.FileEntry> write = new ArrayList<>();
        Set<String> reload = new LinkedHashSet<>();
        Set<String> unload = new LinkedHashSet<>();
        List<String> delete = new ArrayList<>();
        List<String> unchanged = new ArrayList<>();
        Set<String> backups = new LinkedHashSet<>();

        for (ApiTypes.FileEntry file : remote.values()) {
            SyncState.FileState prior = previous.get(file.path);
            String diskHash = diskHashes.get(file.path);
            boolean loaded = isLoaded(file.path, prior, loadedPaths, file.sha256);

            if (prior == null) {
                if (diskHash == null) {
                    write.add(file);
                    reload.add(file.path);
                } else if (diskHash.equals(file.sha256)) {
                    // The file is already there (an older install, or the
                    // state file was lost). Load it, do not rewrite it.
                    reload.add(file.path);
                } else {
                    // Untracked collision: never overwrite silently.
                    backups.add(file.path);
                    write.add(file);
                    reload.add(file.path);
                }
                continue;
            }

            if (diskHash == null) {
                write.add(file);
                reload.add(file.path);
            } else if (!diskHash.equals(prior.writtenHash)) {
                // Someone edited or replaced the managed file locally.
                if (!diskHash.equals(file.sha256)) {
                    backups.add(file.path);
                    write.add(file);
                }
                reload.add(file.path);
            } else if (!file.sha256.equals(prior.writtenHash)) {
                write.add(file);
                reload.add(file.path);
            } else if (!file.sha256.equals(prior.loadedHash) || !loaded) {
                // Content is current but the previous load failed or the
                // server restarted: reload without rewriting.
                reload.add(file.path);
            } else {
                unchanged.add(file.path);
            }
        }

        for (Map.Entry<String, SyncState.FileState> entry : previous.entrySet()) {
            if (remote.containsKey(entry.getKey())) continue;
            delete.add(entry.getKey());
            String diskHash = diskHashes.get(entry.getKey());
            if (diskHash != null && !diskHash.equals(entry.getValue().writtenHash)) {
                backups.add(entry.getKey());
            }
            if (isLoaded(entry.getKey(), entry.getValue(), loadedPaths, entry.getValue().loadedHash)) {
                unload.add(entry.getKey());
            }
        }

        boolean skriptChanged = state.skriptVersion == null
                || !state.skriptVersion.equals(currentSkriptVersion);
        boolean majorityChanged = reload.size() > 5 && reload.size() * 2 > remote.size();
        boolean fullReload = forceFullReload || skriptChanged || majorityChanged;
        if (fullReload) {
            if (loadedPaths != null) {
                unload.addAll(loadedPaths);
            } else {
                unload.addAll(previous.keySet());
            }
            reload.clear();
            reload.addAll(remote.keySet());
            unchanged.clear();
        }

        return new Plan(List.copyOf(write), reload, unload, List.copyOf(delete),
                List.copyOf(unchanged), backups, fullReload);
    }

    private static boolean isLoaded(
            String path,
            SyncState.FileState prior,
            Set<String> loadedPaths,
            String remoteHash
    ) {
        if (loadedPaths != null) return loadedPaths.contains(path);
        // Legacy Skript cannot tell us what is loaded; trust the fact that a
        // successful load recorded the hash.
        return prior != null && remoteHash != null && remoteHash.equals(prior.loadedHash);
    }
}
