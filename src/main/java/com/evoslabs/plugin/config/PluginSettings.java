package com.evoslabs.plugin.config;

import com.evoslabs.plugin.api.ApiUrls;
import org.bukkit.configuration.MemoryConfiguration;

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
        long reloadTimeoutMs,
        boolean autoReload,
        String serverName,
        boolean consoleEnabled,
        long consoleHeartbeatMs,
        long consoleBatchMs,
        int consoleBatchLines,
        int consoleRingCapacity
) {

    public static final String DEFAULT_API_URL = "https://api.evoslabs.dev";
    public static final String DEFAULT_FOLDER = "evoslabs";

    /** Preserves the pre-console constructor for existing callers and tests. */
    public PluginSettings(
            String apiUrl,
            String scriptsFolder,
            int pollIntervalSeconds,
            long verifyWindowMs,
            long reloadTimeoutMs,
            boolean autoReload,
            String serverName
    ) {
        this(apiUrl, scriptsFolder, pollIntervalSeconds, verifyWindowMs,
                reloadTimeoutMs, autoReload, serverName,
                true, 15_000L, 250L, 50, 512);
    }

    public static PluginSettings load(MemoryConfiguration config) {
        String apiUrl;
        try {
            apiUrl = ApiUrls.requireSafe(config.getString("api.url", DEFAULT_API_URL));
        } catch (IllegalArgumentException exception) {
            apiUrl = DEFAULT_API_URL;
        }

        String folder = sanitizeFolder(config.getString("sync.folder", DEFAULT_FOLDER));

        int poll = config.getInt("sync.poll_interval_seconds", 5);
        poll = Math.max(2, Math.min(300, poll));

        long verifyWindow = config.getLong("sync.verify_window_ms", 1500L);
        verifyWindow = Math.max(0L, Math.min(10_000L, verifyWindow));

        long reloadTimeout = config.getLong("sync.reload_timeout_ms", 60_000L);
        reloadTimeout = Math.max(1_000L, Math.min(300_000L, reloadTimeout));

        boolean consoleEnabled = config.getBoolean("console.enabled", true);
        long consoleHeartbeat = config.getLong("console.heartbeat_ms", 15_000L);
        consoleHeartbeat = Math.max(1_000L, Math.min(120_000L, consoleHeartbeat));
        long consoleBatch = config.getLong("console.batch_ms", 250L);
        consoleBatch = Math.max(50L, Math.min(10_000L, consoleBatch));
        int consoleBatchLines = config.getInt("console.batch_lines", 50);
        consoleBatchLines = Math.max(1, Math.min(400, consoleBatchLines));
        int consoleRingCapacity = config.getInt("console.ring_capacity", 512);
        consoleRingCapacity = Math.max(16, Math.min(4_096, consoleRingCapacity));

        return new PluginSettings(
                apiUrl,
                folder,
                poll,
                verifyWindow,
                reloadTimeout,
                config.getBoolean("sync.auto_reload", true),
                config.getString("server_name", ""),
                consoleEnabled,
                consoleHeartbeat,
                consoleBatch,
                consoleBatchLines,
                consoleRingCapacity
        );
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
