package com.evoslabs.plugin.link;

import com.evoslabs.plugin.api.ApiTypes;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WarningEvaluatorTest {

    @Test
    void aMatchingServerHasNoWarnings() {
        assertTrue(WarningEvaluator.evaluate(manifest("2.17", "1.21.5", "paper", "SkBee"),
                info("2.17.1", "1.21.5", "Paper", "SkBee", "WorldEdit")).isEmpty());
    }

    @Test
    void aMissingSkriptIsBlocking() {
        List<ApiTypes.Warning> warnings = WarningEvaluator.evaluate(
                manifest("2.17", "1.21.5", "paper", "SkBee"),
                info(null, "1.21.5", "Paper", "SkBee"));
        assertEquals("skript_missing", warnings.getFirst().code);
        assertEquals("error", warnings.getFirst().severity);
    }

    @Test
    void versionForkAndAddonDriftAreWarnings() {
        List<ApiTypes.Warning> warnings = WarningEvaluator.evaluate(
                manifest("2.17", "1.21.5", "paper", "SkBee", "skript-reflect"),
                info("2.16.2", "26.3", "Purpur", "SkBee"));
        Set<String> codes = warnings.stream().map(w -> w.code).collect(Collectors.toSet());
        assertEquals(Set.of("skript_mismatch", "mc_mismatch", "fork_mismatch", "addon_missing"), codes);
        assertTrue(warnings.stream().allMatch(w -> w.severity.equals("warning")));
    }

    @Test
    void addonNamesMatchWithoutCaseOrPunctuation() {
        assertTrue(WarningEvaluator.evaluate(
                manifest("2.17", "1.21.5", "paper", "skript-reflect"),
                info("2.17.1", "1.21.5", "Paper", "Skript-Reflect")).isEmpty());
    }

    private ApiTypes.Manifest manifest(String skript, String mc, String fork, String... addons) {
        ApiTypes.Manifest manifest = new ApiTypes.Manifest();
        manifest.skriptVersion = skript;
        manifest.mcVersion = mc;
        manifest.fork = fork;
        manifest.addons = List.of(addons);
        return manifest;
    }

    private ApiTypes.ServerInfo info(String skript, String mc, String fork, String... plugins) {
        ApiTypes.ServerInfo info = new ApiTypes.ServerInfo();
        info.skriptVersion = skript;
        info.mcVersion = mc;
        info.fork = fork;
        info.addons = List.of(plugins);
        return info;
    }
}
