package com.evoslabs.plugin.console;

import com.evoslabs.plugin.api.ApiUrls;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Derives the outbound WebSocket endpoint from the validated API base URL.
 *
 * <p>HTTPS maps to WSS. Plain WS is allowed only for the same explicit
 * loopback hosts that plain HTTP allows; bearer tokens are never sent over a
 * non-loopback unencrypted connection. The token travels in the
 * {@code Authorization} header, never in the URL or query string.</p>
 */
public final class ConsoleUrls {
    public static final String CONSOLE_PATH = "/v1/servers/console";

    private ConsoleUrls() {
    }

    public static URI consoleUri(String apiUrl) {
        String safe = ApiUrls.requireSafe(apiUrl);
        URI base;
        try {
            base = new URI(safe);
        } catch (URISyntaxException exception) {
            throw new IllegalArgumentException("Invalid EvosLabs API URL");
        }
        String scheme = base.getScheme();
        String wsScheme;
        if ("https".equalsIgnoreCase(scheme)) {
            wsScheme = "wss";
        } else if ("http".equalsIgnoreCase(scheme) && ApiUrls.isLoopbackHttp(base)) {
            wsScheme = "ws";
        } else {
            throw new IllegalArgumentException("WebSocket console requires HTTPS or loopback HTTP");
        }
        String basePath = base.getPath() == null ? "" : base.getPath();
        while (basePath.endsWith("/")) {
            basePath = basePath.substring(0, basePath.length() - 1);
        }
        try {
            return new URI(wsScheme, null, base.getHost(), base.getPort(),
                    basePath + CONSOLE_PATH, null, null);
        } catch (URISyntaxException exception) {
            throw new IllegalArgumentException("Invalid EvosLabs console URL");
        }
    }
}
