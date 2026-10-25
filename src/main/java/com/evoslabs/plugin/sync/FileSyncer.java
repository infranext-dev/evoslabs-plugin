package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.util.AtomicFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Filesystem side of a sync. Runs off the main thread. */
public final class FileSyncer {

    public record Result(List<String> written, List<String> deleted, List<String> backedUp) {
    }

    public Result apply(
            Path managedRoot,
            Path backupRoot,
            List<ApiTypes.FileContent> files,
            List<String> delete,
            Set<String> backups
    ) throws IOException {
        List<String> written = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        List<String> backedUp = new ArrayList<>();
        String stamp = Instant.now().toString().replace(':', '-');

        for (String path : backups) {
            Path target = PathGuard.resolve(managedRoot, path);
            if (!Files.isRegularFile(target)) continue;
            Path backup = PathGuard.resolve(backupRoot.resolve(stamp), path);
            Files.createDirectories(backup.getParent());
            Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            backedUp.add(path);
        }

        for (ApiTypes.FileContent file : files) {
            Path target = PathGuard.resolve(managedRoot, file.path);
            AtomicFiles.writeString(target, file.content);
            written.add(file.path);
        }

        for (String path : delete) {
            Path target = PathGuard.resolve(managedRoot, path);
            if (!Files.deleteIfExists(target)) continue;
            deleted.add(path);
            pruneEmptyParents(managedRoot, target.getParent());
        }

        return new Result(written, deleted, backedUp);
    }

    /** Remove now-empty folders, never the managed root itself. */
    private void pruneEmptyParents(Path managedRoot, Path directory) {
        Path root = managedRoot.toAbsolutePath().normalize();
        Path current = directory == null ? null : directory.toAbsolutePath().normalize();
        while (current != null && current.startsWith(root) && !current.equals(root)) {
            try (var entries = Files.list(current)) {
                if (entries.findAny().isPresent()) return;
            } catch (IOException exception) {
                return;
            }
            try {
                Files.deleteIfExists(current);
            } catch (IOException exception) {
                return;
            }
            current = current.getParent();
        }
    }
}
