package com.evoslabs.plugin.api;

import java.net.URI;
import java.net.URISyntaxException;

/** Validates the base URL before any API client or bearer token can use it. */
public final class ApiUrls {

    private static final String REJECTION_MESSAGE = "Invalid or unsafe EvosLabs API URL";

    private ApiUrls() {
    }

    public static String requireSafe(String value) {
        String candidate = value == null ? "" : value.trim();
        if (candidate.isEmpty()) throw rejection();

        URI uri;
        try {
            uri = new URI(candidate);
        } catch (URISyntaxException exception) {
            throw rejection();
        }

        String scheme = uri.getScheme();
        String host = uri.getHost();
        boolean supportedScheme = "https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme);
        if (uri.isOpaque()
                || !supportedScheme
                || host == null
                || host.isBlank()
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || ("http".equalsIgnoreCase(scheme) && !isLoopbackHttp(uri))) {
            throw rejection();
        }

        return trimTrailingSlash(candidate);
    }

    public static boolean isLoopbackHttp(URI uri) {
        if (uri == null || !"http".equalsIgnoreCase(uri.getScheme())) return false;
        String host = uri.getHost();
        // This JDK exposes an IPv6 URI host in bracketed form. Accept only the
        // loopback literal, never expanded, mapped, or other IPv6 spellings.
        return "127.0.0.1".equals(host)
                || "localhost".equals(host)
                || "::1".equals(host)
                || "[::1]".equals(host);
    }

    private static String trimTrailingSlash(String value) {
        String out = value;
        while (out.endsWith("/")) out = out.substring(0, out.length() - 1);
        return out;
    }

    private static IllegalArgumentException rejection() {
        return new IllegalArgumentException(REJECTION_MESSAGE);
    }
}
