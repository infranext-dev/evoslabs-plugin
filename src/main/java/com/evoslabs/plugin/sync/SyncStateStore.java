package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.util.AtomicFiles;
import com.evoslabs.plugin.util.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Loads and saves {@link SyncState} in plugins/EvosLabs/sync-state.json. */
public final class SyncStateStore {

    private final Path file;

    public SyncStateStore(Path dataFolder) {
        this.file = dataFolder.resolve("sync-state.json");
    }

    public SyncState load() {
        if (!Files.isRegularFile(file)) return new SyncState();
        try {
            SyncState state = Json.gson().fromJson(Files.readString(file), SyncState.class);
            if (state == null) return new SyncState();
            if (state.files == null) state.files = new java.util.LinkedHashMap<>();
            return state;
        } catch (Exception exception) {
            // A truncated or hand-edited state must not wedge syncing. Keep
            // the broken file for inspection and start clean.
            try {
                Path broken = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
                Files.move(file, broken, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // The next save overwrites it anyway.
            }
            return new SyncState();
        }
    }

    public void save(SyncState state) throws IOException {
        AtomicFiles.writeString(file, Json.gson().toJson(state));
    }

    public void clear() {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // Best effort; the next save replaces it.
        }
    }

    public Path file() {
        return file;
    }
}
