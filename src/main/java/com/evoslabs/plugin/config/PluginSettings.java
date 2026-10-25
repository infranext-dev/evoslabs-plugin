package com.evoslabs.plugin.config;

import org.bukkit.configuration.file.FileConfiguration;

/**
 * Immutable view of config.yml.
 *
 * Every value is clamped or normalised here, so the rest of the plugin never
 * has to defend against a malformed configuration file.
 */
public record PluginSettings(
        String apiUrl,
        String scriptsFolder,
        int pollIntervalSeconds,
        long verifyWindowMs,
        boolean autoReload,
        String serverName
) {

    public static final String DEFAULT_API_URL = "https://api.evoslabs.dev";
    public static final String DEFAULT_FOLDER = "evoslabs";

    public static PluginSettings load(FileConfiguration config) {
        String apiUrl = trimTrailingSlash(config.getString("api.url", DEFAULT_API_URL));
        if (apiUrl.isBlank() || !(apiUrl.startsWith("https://") || apiUrl.startsWith("http://"))) {
            apiUrl = DEFAULT_API_URL;
        }

        String folder = sanitizeFolder(config.getString("sync.folder", DEFAULT_FOLDER));

        int poll = config.getInt("sync.poll_interval_seconds", 5);
        poll = Math.max(2, Math.min(300, poll));

        long verifyWindow = config.getLong("sync.verify_window_ms", 1500L);
        verifyWindow = Math.max(0L, Math.min(10_000L, verifyWindow));

        return new PluginSettings(
                apiUrl,
                folder,
                poll,
                verifyWindow,
                config.getBoolean("sync.auto_reload", true),
                config.getString("server_name", "")
        );
    }

    private static String trimTrailingSlash(String value) {
        String out = value == null ? "" : value.trim();
        while (out.endsWith("/")) out = out.substring(0, out.length() - 1);
        return out;
    }

    /** A folder name, not a path: one segment, no traversal, no separators. */
    private static String sanitizeFolder(String value) {
        String out = value == null ? "" : value.trim();
        if (out.isEmpty()
                || out.contains("/")
                || out.contains("\\")
                || out.contains("..")
                || out.startsWith(".")) {
            return DEFAULT_FOLDER;
        }
        return out;
    }
}
