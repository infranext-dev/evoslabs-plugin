package com.evoslabs.plugin.enforce;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccessScopeTest {
    @TempDir
    Path temp;

    private AccessScope scope() throws IOException {
        Path root = temp.resolve("server");
        Files.createDirectories(root.resolve("plugins/TestPlugin"));
        Files.createDirectories(root.resolve("plugins/EvosLabs"));
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("world/datapacks/pack/data/functions"));
        Files.createDirectories(root.resolve("world/region"));
        Files.createDirectories(root.resolve("logs"));
        Files.createDirectories(root.resolve("crash-reports"));
        Files.createDirectories(root.resolve("libraries"));
        Files.createDirectories(root.resolve("versions"));
        Files.createDirectories(root.resolve("cache"));
        Files.createDirectories(root.resolve(".paper-remapped"));
        return new AccessScope(root);
    }

    @Test
    void allowsLockedWritePaths() throws Exception {
        AccessScope scope = scope();
        String[] allowed = {
                "plugins/TestPlugin/config.yml",
                "plugins/TestPlugin/sub/data.json",
                "server.properties",
                "config/paper-global.yml",
                "config/paper-world-defaults.yml",
                "bukkit.yml",
                "spigot.yml",
                "commands.yml",
                "permissions.yml",
                "help.yml",
                "world/datapacks/pack/data/functions/tick.mcfunction",
                "world/paper-world.yml",
                "world_nether/paper-world.yml",
        };
        for (String path : allowed) {
            assertTrue(scope.resolveWrite(path).startsWith(scope.serverRoot()), path);
        }
    }

    @Test
    void deniesWritesOutsideLockedScopeIncludingOwnDirectory() throws Exception {
        AccessScope scope = scope();
        String[] denied = {
                "plugins/EvosLabs/config.yml",
                "plugins/EvosLabs/server-token",
                "plugins/EvosLabs/secret-vault.key",
                "plugins",
                "plugins/TestPlugin/plugin.jar",
                "world/level.dat",
                "world/region/r.0.0.mca",
                "libraries/foo/bar.jar",
                "versions/1.21/server.jar",
                "cache/paper/foo",
                ".paper-remapped/x",
                "config/other.yml",
                "server-icon.png",
                "ops.json",
        };
        for (String path : denied) {
            ScopeViolationException error = assertThrows(
                    ScopeViolationException.class, () -> scope.resolveWrite(path), path);
            assertFalse(error.code().isBlank(), path);
        }
        assertEquals("JAR_WRITE_REQUIRES_DEPLOY", assertThrows(
                ScopeViolationException.class,
                () -> scope.resolveWrite("plugins/TestPlugin/plugin.jar")).code());
        assertEquals("NEVER_ACCESS", assertThrows(
                ScopeViolationException.class,
                () -> scope.resolveWrite("libraries/foo/bar.jar")).code());
    }

    @Test
    void rejectsTraversalAbsoluteAndMalformedPaths() throws Exception {
        AccessScope scope = scope();
        String[] bad = {
                "../evil.yml",
                "plugins/TestPlugin/../../EvosLabs/config.yml",
                "/etc/passwd",
                "\\\\windows\\\\evil.yml",
                "C:/Windows/x",
                "plugins//TestPlugin/config.yml",
                "plugins/./TestPlugin/config.yml",
                "plugins/TestPlugin/",
                "",
                "   ",
                "plugins/TestPlugin/config.yml\0.txt",
        };
        for (String path : bad) {
            assertThrows(ScopeViolationException.class, () -> scope.resolveWrite(path), path);
        }
    }

    @Test
    void rejectsSymlinkComponentsInWriteAndReadPaths() throws Exception {
        AccessScope scope = scope();
        Path outside = Files.createDirectories(temp.resolve("outside"));
        Files.writeString(outside.resolve("config.yml"), "x");
        Path link = scope.serverRoot().resolve("plugins/TestPlugin/linked");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException exception) {
            return; // filesystem does not support symlinks
        }
        ScopeViolationException write = assertThrows(ScopeViolationException.class,
                () -> scope.resolveWrite("plugins/TestPlugin/linked/config.yml"));
        assertEquals("SYMLINK", write.code());

        Path outsideLog = Files.writeString(outside.resolve("latest.log"), "x");
        Path logLink = scope.serverRoot().resolve("logs/latest.log");
        Files.createSymbolicLink(logLink, outsideLog);
        ScopeViolationException read = assertThrows(ScopeViolationException.class,
                () -> scope.resolveRead("logs/latest.log"));
        assertEquals("SYMLINK", read.code());
        assertTrue(Files.exists(outsideLog));
    }

    @Test
    void allowsOnlyListedReadPaths() throws Exception {
        AccessScope scope = scope();
        String[] allowed = {
                "logs/latest.log",
                "logs/2026-12-24-1.log.gz",
                "crash-reports/crash-2026-12-24.txt",
                "whitelist.json",
                "ops.json",
                "banned-players.json",
                "banned-ips.json",
                "usercache.json",
                "eula.txt",
        };
        for (String path : allowed) {
            assertTrue(scope.resolveRead(path).startsWith(scope.serverRoot()), path);
        }
        String[] denied = {
                "server.properties",
                "plugins/TestPlugin/config.yml",
                "world/level.dat",
                "libraries/foo.jar",
                "versions/1.21/server.jar",
                "cache/x",
                ".paper-remapped/x",
                "logs",
                "other.txt",
                "plugins/EvosLabs/server-token",
        };
        for (String path : denied) {
            assertThrows(ScopeViolationException.class, () -> scope.resolveRead(path), path);
        }
    }

    @Test
    void neverScopeOverridesMalformedWorldLookingPaths() throws Exception {
        AccessScope scope = scope();
        for (String path : new String[]{
                "libraries/x", "versions/1.21/x", "cache/x", ".paper-remapped/x",
                "world/level.dat", "world/region/r.0.0.mca",
        }) {
            assertEquals("NEVER_ACCESS", assertThrows(
                    ScopeViolationException.class, () -> scope.resolveRead(path), path).code());
            assertThrows(ScopeViolationException.class, () -> scope.resolveWrite(path), path);
        }
    }

    @Test
    void jarWritesOnlyThroughMarketplaceOrDeployOperations() throws Exception {
        AccessScope scope = scope();
        assertTrue(scope.resolve(OperationType.JAR_WRITE_MARKETPLACE, "plugins/TestPlugin/foo.jar")
                .endsWith("foo.jar"));
        assertTrue(scope.resolve(OperationType.JAR_WRITE_DEPLOY, "plugins/TestPlugin/foo.jar")
                .endsWith("foo.jar"));
        assertThrows(ScopeViolationException.class,
                () -> scope.resolve(OperationType.FILE_WRITE, "plugins/TestPlugin/foo.jar"));
        assertThrows(ScopeViolationException.class,
                () -> scope.resolve(OperationType.FILE_DELETE, "plugins/TestPlugin/foo.jar"));
        assertEquals("SCOPE_DENIED", assertThrows(ScopeViolationException.class,
                () -> scope.resolve(OperationType.JAR_WRITE_MARKETPLACE, "plugins/TestPlugin/config.yml")).code());
        assertThrows(ScopeViolationException.class,
                () -> scope.resolve(OperationType.JAR_WRITE_MARKETPLACE, "world/datapacks/foo.jar"));
        assertThrows(ScopeViolationException.class,
                () -> scope.resolve(OperationType.JAR_WRITE_DEPLOY, "plugins/EvosLabs/EvosLabs.jar"));
    }

    @Test
    void sensitiveFilesAreTierRaised() throws Exception {
        AccessScope scope = scope();
        assertEquals(3, scope.tier("permissions.yml"));
        assertEquals(3, scope.tier("commands.yml"));
        assertEquals(3, scope.tier("world/datapacks/pack/data/functions/tick.mcfunction"));
        assertEquals(2, scope.tier("server.properties"));
        assertEquals(2, scope.tier("config/paper-global.yml"));
        assertEquals(2, scope.tier("world/paper-world.yml"));
        assertEquals(1, scope.tier("plugins/TestPlugin/config.yml"));
        assertTrue(scope.isSensitive("permissions.yml"));
        assertFalse(scope.isSensitive("plugins/TestPlugin/config.yml"));
    }
}
