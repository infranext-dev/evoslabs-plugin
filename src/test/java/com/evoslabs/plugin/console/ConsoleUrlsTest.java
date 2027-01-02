package com.evoslabs.plugin.console;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleUrlsTest {

    @Test
    void httpsMapsToWssConsolePath() {
        assertEquals(URI.create("wss://api.evoslabs.dev/v1/servers/console"),
                ConsoleUrls.consoleUri("https://api.evoslabs.dev"));
        assertEquals(URI.create("wss://api.evoslabs.dev/base/v1/servers/console"),
                ConsoleUrls.consoleUri("https://api.evoslabs.dev/base/"));
    }

    @Test
    void loopbackHttpMapsToPlainWsForLocalTests() {
        assertEquals(URI.create("ws://127.0.0.1:8080/v1/servers/console"),
                ConsoleUrls.consoleUri("http://127.0.0.1:8080"));
        assertEquals(URI.create("ws://localhost:3000/v1/servers/console"),
                ConsoleUrls.consoleUri("http://localhost:3000/"));
    }

    @Test
    void nonLoopbackHttpAndUnsafeUrlsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ConsoleUrls.consoleUri("http://example.com"));
        assertThrows(IllegalArgumentException.class,
                () -> ConsoleUrls.consoleUri("http://192.0.2.1:8080"));
        assertThrows(IllegalArgumentException.class,
                () -> ConsoleUrls.consoleUri("https://user:pass@api.evoslabs.dev"));
        assertThrows(IllegalArgumentException.class,
                () -> ConsoleUrls.consoleUri("wss://api.evoslabs.dev"));
    }
}
