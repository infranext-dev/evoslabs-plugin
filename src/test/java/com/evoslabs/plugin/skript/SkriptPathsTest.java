package com.evoslabs.plugin.skript;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SkriptPathsTest {

    @Test
    void aFileOutsideTheManagedRootIsNotAProjectPath(@TempDir Path temp) {
        Path scripts = temp.resolve("scripts");
        Path managed = scripts.resolve("evoslabs");

        assertNull(SkriptPaths.relative(managed, scripts.resolve("other.sk")));
        assertEquals(
                "scripts/hello.sk",
                SkriptPaths.relative(managed, managed.resolve("scripts/hello.sk")));
    }
}
