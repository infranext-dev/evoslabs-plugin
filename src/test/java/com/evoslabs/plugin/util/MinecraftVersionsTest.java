package com.evoslabs.plugin.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MinecraftVersionsTest {

    @Test
    void parsesLegacyPaperVersion() {
        assertEquals("1.21.11", MinecraftVersions.fromBukkit("1.21.11-R0.1-SNAPSHOT"));
    }

    @Test
    void parsesCurrentPaperVersion() {
        assertEquals("26.3", MinecraftVersions.fromBukkit("26.3-build.278"));
    }

    @Test
    void preservesUnexpectedNonBlankInput() {
        assertEquals("custom", MinecraftVersions.fromBukkit("custom"));
    }
}
