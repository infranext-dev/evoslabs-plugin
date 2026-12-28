package com.evoslabs.plugin.util;

import com.evoslabs.plugin.api.ApiTypes;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonTest {

    @Test
    void roundTripsApiTypes() {
        ApiTypes.SyncResult original = new ApiTypes.SyncResult();
        original.ok = true;
        original.startedAt = 1_700_000_000_000L;
        original.finishedAt = 1_700_000_001_234L;
        original.durationMs = 1_234L;
        original.scripts.add(new ApiTypes.ScriptResult(
                "scripts/example.sk", "loaded", "Loaded <example> & preserved"));
        original.errors.add(new ApiTypes.Diagnostic(
                "scripts/example.sk", 42, "error", "Bad <syntax> & preserved"));
        original.reloaded = true;
        original.fullReload = true;
        original.mcVersion = "1.21.11";
        original.skriptVersion = "2.9.0";
        original.pluginVersion = "0.1.0-SNAPSHOT";
        original.registeredCommands = java.util.List.of("heal", "warp");

        String json = Json.gson().toJson(original);
        ApiTypes.SyncResult parsed = Json.parse(json, ApiTypes.SyncResult.class);

        assertTrue(parsed.ok);
        assertEquals(1_700_000_000_000L, parsed.startedAt);
        assertEquals(1_700_000_001_234L, parsed.finishedAt);
        assertEquals(1_234L, parsed.durationMs);
        assertEquals(1, parsed.scripts.size());
        assertEquals("scripts/example.sk", parsed.scripts.get(0).path);
        assertEquals("loaded", parsed.scripts.get(0).status);
        assertEquals("Loaded <example> & preserved", parsed.scripts.get(0).message);
        assertEquals(1, parsed.errors.size());
        assertEquals("scripts/example.sk", parsed.errors.get(0).path);
        assertEquals(42, parsed.errors.get(0).line);
        assertEquals("error", parsed.errors.get(0).severity);
        assertEquals("Bad <syntax> & preserved", parsed.errors.get(0).message);
        assertTrue(parsed.warnings.isEmpty());
        assertTrue(parsed.reloaded);
        assertTrue(parsed.fullReload);
        assertEquals("1.21.11", parsed.mcVersion);
        assertEquals("2.9.0", parsed.skriptVersion);
        assertEquals("0.1.0-SNAPSHOT", parsed.pluginVersion);
        assertEquals(java.util.List.of("heal", "warp"), parsed.registeredCommands);
    }

    @Test
    void optionalServerStateFieldsAreOptionalOnTheWire() {
        ApiTypes.ServerInfo minimal = new ApiTypes.ServerInfo();
        minimal.name = "server";
        minimal.fork = "Paper";
        minimal.mcVersion = "1.21";
        minimal.skriptVersion = "2.17.2";
        minimal.pluginVersion = "0.2.0";
        minimal.addons = java.util.List.of("Skript");

        String minimalJson = Json.gson().toJson(minimal);
        assertTrue(!minimalJson.contains("installedPlugins"));
        assertTrue(!minimalJson.contains("permissionPluginPresent"));
        assertTrue(!minimalJson.contains("defaultPlayerCapabilities"));
        assertEquals("server", Json.parse(minimalJson, ApiTypes.ServerInfo.class).name);

        ApiTypes.ServerInfo full = new ApiTypes.ServerInfo();
        full.name = "server";
        full.fork = "Paper";
        full.mcVersion = "1.21";
        full.skriptVersion = "2.17.2";
        full.pluginVersion = "0.2.0";
        full.addons = java.util.List.of("LuckPerms", "Skript");
        full.installedPlugins = java.util.List.of("LuckPerms 5.4.7", "Skript 2.17.2");
        full.permissionPluginPresent = true;

        String fullJson = Json.gson().toJson(full);
        ApiTypes.ServerInfo parsed = Json.parse(fullJson, ApiTypes.ServerInfo.class);
        assertEquals(java.util.List.of("LuckPerms 5.4.7", "Skript 2.17.2"), parsed.installedPlugins);
        assertEquals(Boolean.TRUE, parsed.permissionPluginPresent);
        assertTrue(!fullJson.contains("defaultPlayerCapabilities"));
    }
}
