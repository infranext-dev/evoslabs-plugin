package com.evoslabs.plugin.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiUrlsTest {

    private static final String FIXED_MESSAGE = "Invalid or unsafe EvosLabs API URL";

    @Test
    void allowsIpv4LoopbackHttp() {
        assertEquals("http://127.0.0.1:8080",
                ApiUrls.requireSafe("http://127.0.0.1:8080/"));
    }

    @Test
    void allowsLocalhostHttp() {
        assertEquals("http://localhost:8080",
                ApiUrls.requireSafe("http://localhost:8080/"));
    }

    @Test
    void allowsIpv6LoopbackHttp() {
        assertEquals("http://[::1]:8080",
                ApiUrls.requireSafe("http://[::1]:8080/"));
    }

    @Test
    void allowsHttpsWithoutLoopback() {
        assertEquals("https://api.example.com",
                ApiUrls.requireSafe("https://api.example.com"));
    }

    @Test
    void preservesHttpsPathWhileRemovingTrailingSlashes() {
        assertEquals("https://api.example.com:8443/root/api",
                ApiUrls.requireSafe("https://api.example.com:8443/root/api///"));
    }

    @Test
    void identifiesOnlyPlainHttpLoopback() {
        assertTrue(ApiUrls.isLoopbackHttp(URI.create("http://127.0.0.1:8080/")));
        assertTrue(ApiUrls.isLoopbackHttp(URI.create("http://localhost:8080/")));
        assertTrue(ApiUrls.isLoopbackHttp(URI.create("http://[::1]:8080/")));
        assertFalse(ApiUrls.isLoopbackHttp(URI.create("https://127.0.0.1:8080/")));
        assertFalse(ApiUrls.isLoopbackHttp(URI.create("http://192.0.2.1/")));
    }

    @ParameterizedTest
    @MethodSource("unsafeUrls")
    void rejectsUnsafeUrlsWithFixedMessage(String value) {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> ApiUrls.requireSafe(value));
        assertEquals(FIXED_MESSAGE, exception.getMessage());
    }

    @Test
    void rejectsNullUrlWithFixedMessage() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> ApiUrls.requireSafe(null));
        assertEquals(FIXED_MESSAGE, exception.getMessage());
    }

    @Test
    void rejectsNonLoopbackHttpAtApiConstruction() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new EvosApi("http://192.0.2.1", "test-version"));
        assertEquals(FIXED_MESSAGE, exception.getMessage());
    }

    static Stream<String> unsafeUrls() {
        return Stream.of(
                "",
                "   ",
                "not a URI",
                "://bad",
                "https://",
                "https:///missing-host",
                "https:api.example.com",
                "//api.example.com/path",
                "/relative/path",
                "https://user:secret@api.example.com",
                "http://user:secret@127.0.0.1:8080",
                "https://api.example.com?token=secret",
                "https://api.example.com?",
                "https://api.example.com#secret",
                "https://api.example.com#",
                "ftp://api.example.com",
                "file:///tmp/evoslabs",
                "http://192.0.2.1",
                "http://example.com",
                "http://127.0.0.1.evil.example",
                "http://localhost.evil.example",
                "http://evil-localhost",
                "http://127.1",
                "http://127.0.1",
                "http://2130706433",
                "http://0x7f000001",
                "http://0177.0.0.1",
                "http://[0:0:0:0:0:0:0:1]:8080",
                "http://[0::1]:8080",
                "http://[::ffff:127.0.0.1]:8080",
                "http://[::2]:8080"
        );
    }
}
