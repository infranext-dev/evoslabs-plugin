package com.evoslabs.plugin.link;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerStateTest {

    private static List<ServerState.EnabledPlugin> enabled(ServerState.PluginSnapshot... snapshots) {
        return ServerState.enabledPlugins(List.of(snapshots));
    }

    @Test
    void luckPermsEnabledReportsTrueAndNamesWithVersions() {
        List<ServerState.EnabledPlugin> plugins = enabled(
                new ServerState.PluginSnapshot("Skript", "2.17.2", true),
                new ServerState.PluginSnapshot("LuckPerms", "5.4.7", true));

        assertTrue(ServerState.permissionPluginPresent(plugins, false));
        assertEquals(
                List.of("LuckPerms 5.4.7", "Skript 2.17.2"),
                ServerState.installedPlugins(plugins));
    }

    @Test
    void noPermissionPluginReportsFalse() {
        List<ServerState.EnabledPlugin> plugins = enabled(
                new ServerState.PluginSnapshot("Skript", "2.17.2", true),
                new ServerState.PluginSnapshot("EvosLabs", "0.2.0", true));

        assertFalse(ServerState.permissionPluginPresent(plugins, false));
        assertEquals(
                List.of("EvosLabs 0.2.0", "Skript 2.17.2"),
                ServerState.installedPlugins(plugins));
    }

    @Test
    void vaultWithoutProviderReportsFalse() {
        List<ServerState.EnabledPlugin> plugins = enabled(
                new ServerState.PluginSnapshot("Vault", "1.7.3", true));

        assertFalse(ServerState.permissionPluginPresent(plugins, false));
        assertEquals(List.of("Vault 1.7.3"), ServerState.installedPlugins(plugins));
    }

    @Test
    void vaultWithRegisteredProviderReportsTrue() {
        List<ServerState.EnabledPlugin> plugins = enabled(
                new ServerState.PluginSnapshot("Vault", "1.7.3", true),
                new ServerState.PluginSnapshot("CustomPerms", "1.0.0", true));

        assertTrue(ServerState.permissionPluginPresent(plugins, true));
    }

    @Test
    void vaultProviderFlagWithoutEnabledVaultReportsFalse() {
        List<ServerState.EnabledPlugin> plugins = enabled(
                new ServerState.PluginSnapshot("Skript", "2.17.2", true));

        assertFalse(ServerState.permissionPluginPresent(plugins, true));
    }

    @Test
    void disabledLuckPermsIsExcludedAndReportsFalse() {
        List<ServerState.PluginSnapshot> snapshots = List.of(
                new ServerState.PluginSnapshot("LuckPerms", "5.4.7", false),
                new ServerState.PluginSnapshot("Skript", "2.17.2", true));
        List<ServerState.EnabledPlugin> plugins = ServerState.enabledPlugins(snapshots);

        assertFalse(ServerState.permissionPluginPresent(plugins, false));
        assertEquals(List.of("Skript 2.17.2"), ServerState.installedPlugins(plugins));
    }

    @Test
    void installedPluginsAreBoundedAndTruncated() {
        List<ServerState.PluginSnapshot> snapshots = new ArrayList<>();
        for (int i = 0; i < 205; i++) {
            snapshots.add(new ServerState.PluginSnapshot(
                    String.format("Plugin%03d", i), "1.0.0", true));
        }
        snapshots.add(new ServerState.PluginSnapshot(
                "LongName", "a".repeat(100), true));

        List<String> installed = ServerState.installedPlugins(
                ServerState.enabledPlugins(snapshots));

        assertEquals(200, installed.size());
        assertTrue(installed.stream().allMatch(entry -> entry.length() <= 64));
        assertEquals("LongName " + "a".repeat(55), installed.get(0));
        assertTrue(installed.contains("Plugin000 1.0.0"));
        assertTrue(installed.contains("Plugin198 1.0.0"));
        assertFalse(installed.contains("Plugin199 1.0.0"));
    }
}
