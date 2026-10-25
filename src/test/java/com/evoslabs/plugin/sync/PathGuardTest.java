package com.evoslabs.plugin.sync;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PathGuardTest {

    private final Path root = Path.of("/server/plugins/Skript/scripts/evoslabs");

    @Test
    void resolvesNestedProjectPaths() throws IOException {
        assertEquals(root.resolve("kits/daily.sk"), PathGuard.resolve(root, "kits/daily.sk"));
    }

    @Test
    void rejectsTraversalAndAbsolutePaths() {
        for (String path : new String[]{
                "../evil.sk",
                "kits/../../evil.sk",
                "/etc/passwd",
                "\\windows\\evil.sk",
                "a//b.sk",
                "",
        }) {
            assertThrows(IOException.class, () -> PathGuard.resolve(root, path), path);
        }
    }
}
