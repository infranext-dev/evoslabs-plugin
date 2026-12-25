package com.evoslabs.plugin.config;

import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PluginSettingsTest {

    @Test
    void rejectsNonLoopbackHttp() {
        assertEquals(PluginSettings.DEFAULT_API_URL,
                PluginSettings.load(configWithApiUrl("http://example.com")).apiUrl());
    }

    @Test
    void allowsExplicitLoopbackHttp() {
        assertEquals("http://127.0.0.1:8080",
                PluginSettings.load(configWithApiUrl("http://127.0.0.1:8080/")).apiUrl());
    }

    @Test
    void allowsLocalhostLoopbackHttp() {
        assertEquals("http://localhost:8080",
                PluginSettings.load(configWithApiUrl("http://localhost:8080/")).apiUrl());
    }

    @Test
    void allowsIpv6LoopbackHttp() {
        assertEquals("http://[::1]:8080",
                PluginSettings.load(configWithApiUrl("http://[::1]:8080/")).apiUrl());
    }

    @Test
    void allowsHttpsWithoutLoopback() {
        assertEquals("https://api.example.com",
                PluginSettings.load(configWithApiUrl("https://api.example.com")).apiUrl());
    }

    @Test
    void preservesHttpsPathWhileRemovingTrailingSlashes() {
        assertEquals("https://api.example.com/root/api",
                PluginSettings.load(configWithApiUrl("https://api.example.com/root/api///")).apiUrl());
    }

    @ParameterizedTest
    @MethodSource("unsafeUrls")
    void fallsBackToDefaultForUnsafeUrl(String value) {
        assertEquals(PluginSettings.DEFAULT_API_URL,
                PluginSettings.load(configWithApiUrl(value)).apiUrl());
    }

    @Test
    void fallsBackToDefaultForNullUrl() {
        assertEquals(PluginSettings.DEFAULT_API_URL,
                PluginSettings.load(configWithApiUrl(null)).apiUrl());
    }

    @Test
    void defaultsReloadTimeoutToSixtySeconds() {
        assertEquals(60_000, PluginSettings.load(new MemoryConfiguration()).reloadTimeoutMs());
    }

    @Test
    void allowsExactMinimumReloadTimeout() {
        assertEquals(1_000, settingsWithReloadTimeout(1_000).reloadTimeoutMs());
    }

    @Test
    void allowsExactMaximumReloadTimeout() {
        assertEquals(300_000, settingsWithReloadTimeout(300_000).reloadTimeoutMs());
    }

    @Test
    void clampsReloadTimeoutBelowMinimum() {
        assertEquals(1_000, settingsWithReloadTimeout(999).reloadTimeoutMs());
    }

    @Test
    void clampsReloadTimeoutAboveMaximum() {
        assertEquals(300_000, settingsWithReloadTimeout(300_001).reloadTimeoutMs());
    }

    private static PluginSettings settingsWithReloadTimeout(long value) {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("sync.reload_timeout_ms", value);
        return PluginSettings.load(config);
    }

    private static MemoryConfiguration configWithApiUrl(String value) {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("api.url", value);
        return config;
    }

    static Stream<String> unsafeUrls() {
        return Stream.of(
                "",
                "   ",
                "not a URI",
                "https:///missing-host",
                "https:api.example.com",
                "https://user:secret@api.example.com",
                "https://api.example.com?token=secret",
                "https://api.example.com#secret",
                "ftp://api.example.com",
                "http://192.0.2.1",
                "http://127.0.0.1.evil.example",
                "http://localhost.evil.example",
                "http://127.1",
                "http://2130706433",
                "http://[0:0:0:0:0:0:0:1]:8080",
                "http://[0::1]:8080"
        );
    }
}
