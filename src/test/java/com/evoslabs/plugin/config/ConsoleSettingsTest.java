package com.evoslabs.plugin.config;

import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleSettingsTest {

    @Test
    void consoleDefaultsAreEnabledWithBoundedValues() {
        PluginSettings settings = PluginSettings.load(new MemoryConfiguration());
        assertTrue(settings.consoleEnabled());
        assertEquals(15_000L, settings.consoleHeartbeatMs());
        assertEquals(250L, settings.consoleBatchMs());
        assertEquals(50, settings.consoleBatchLines());
        assertEquals(512, settings.consoleRingCapacity());
    }

    @Test
    void consoleValuesAreClamped() {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("console.heartbeat_ms", 1);
        config.set("console.batch_ms", 999_999);
        config.set("console.batch_lines", 0);
        config.set("console.ring_capacity", 9_999);
        PluginSettings settings = PluginSettings.load(config);
        assertEquals(1_000L, settings.consoleHeartbeatMs());
        assertEquals(10_000L, settings.consoleBatchMs());
        assertEquals(1, settings.consoleBatchLines());
        assertEquals(4_096, settings.consoleRingCapacity());
    }

    @Test
    void legacyConstructorKeepsConsoleDefaults() {
        PluginSettings settings = new PluginSettings(
                "https://api.example.test", "evoslabs", 5, 1500L, 60_000L, true, "name");
        assertTrue(settings.consoleEnabled());
        assertEquals(512, settings.consoleRingCapacity());
    }
}
