package com.evoslabs.plugin.link;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.Set;

/**
 * The server's bearer token.
 *
 * It lives in its own file rather than config.yml so `/evos reload`, a config
 * copy, or a screenshot of the config can never leak it. The file is made
 * owner-only where the OS supports POSIX permissions; the token is never
 * logged.
 */
public final class ServerTokenStore {

    private final Path file;

    public ServerTokenStore(Path dataFolder) {
        this.file = dataFolder.resolve("server-token");
    }

    public Optional<String> read() {
        try {
            if (!Files.isRegularFile(file)) return Optional.empty();
            String token = Files.readString(file, StandardCharsets.UTF_8).trim();
            return token.isEmpty() ? Optional.empty() : Optional.of(token);
        } catch (IOException exception) {
            return Optional.empty();
        }
    }

    public void write(String token) throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(file, token, StandardCharsets.UTF_8);
        restrictPermissions();
    }

    public void clear() {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // Best effort: a stale token file is replaced on the next link.
        }
    }

    public Path file() {
        return file;
    }

    private void restrictPermissions() {
        try {
            Set<PosixFilePermission> permissions = PosixFilePermissions.fromString("rw-------");
            Files.setPosixFilePermissions(file, permissions);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Windows and non-POSIX filesystems: the file is still outside
            // config.yml and never printed.
        }
    }
}
