package com.evoslabs.plugin.skript;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SkriptPathsTest {

    @Test
    void aProjectPathBecomesTheNameSkReloadUnderstands(@TempDir Path temp) {
        Path scripts = temp.resolve("plugins/Skript/scripts");
        Path managed = scripts.resolve("evoslabs");

        assertEquals(
                "evoslabs/scripts/hello.sk",
                SkriptPaths.skriptName(scripts, managed, "scripts/hello.sk"));
        assertEquals(
                "evoslabs/lib/util.sk",
                SkriptPaths.skriptName(scripts, managed, "lib/util.sk"));
    }

    @Test
    void aFileOutsideTheManagedRootIsNotAProjectPath(@TempDir Path temp) {
        Path scripts = temp.resolve("scripts");
        Path managed = scripts.resolve("evoslabs");

        assertNull(SkriptPaths.relative(managed, scripts.resolve("other.sk")));
        assertEquals(
                "scripts/hello.sk",
                SkriptPaths.relative(managed, managed.resolve("scripts/hello.sk")));
    }

    @Test
    void anUnrelatedRootKeepsTheProjectPath(@TempDir Path temp) {
        Path scripts = temp.resolve("scripts");
        Path other = temp.resolve("elsewhere");

        assertEquals("scripts/hello.sk", SkriptPaths.skriptName(scripts, other, "scripts/hello.sk"));
        assertEquals("scripts/hello.sk", SkriptPaths.skriptName(null, other, "scripts/hello.sk"));
    }
}
