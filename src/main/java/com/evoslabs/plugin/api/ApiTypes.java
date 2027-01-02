package com.evoslabs.plugin.api;

import java.util.ArrayList;
import java.util.List;

/**
 * Wire-format DTOs for the EvosLabs server sync HTTP API.
 *
 * Public fields rather than records: Gson leaves absent optional fields null,
 * and the API may add fields without breaking an installed plugin.
 */
public final class ApiTypes {

    private ApiTypes() {
    }

    public static final class Manifest {
        public String fork;
        public String mcVersion;
        public String skriptVersion;
        public List<String> addons = new ArrayList<>();
        public List<String> sharedVars = new ArrayList<>();
    }

    public static final class ServerInfo {
        public String name;
        public String fork;
        public String mcVersion;
        /** Null when Skript is not installed. */
        public String skriptVersion;
        public String pluginVersion;
        /** Every installed Bukkit plugin name; the backend matches addons. */
        public List<String> addons = new ArrayList<>();
        /**
         * Names and versions of enabled plugins, e.g. "LuckPerms 5.4.7".
         * Null omits the field; an old backend ignores it and a new backend
         * treats an absent field as unknown.
         */
        public List<String> installedPlugins;
        /**
         * True only when an enabled known permission plugin or an active
         * Vault permission provider is present. Null omits the field.
         */
        public Boolean permissionPluginPresent;
        /**
         * Default non-op capabilities. Always null (omitted) because Bukkit
         * does not expose a reliable default permission view for vanilla
         * commands; sending a guess would be a false claim.
         */
        public List<String> defaultPlayerCapabilities;
    }

    public static final class Warning {
        public String code;
        public String severity;
        public String message;
    }

    public static final class Project {
        public String id;
        public String name;
        public Manifest manifest;
    }

    public static final class LinkResponse {
        public String serverId;
        public String token;
        public Project project;
        public List<Warning> warnings = new ArrayList<>();
    }

    public static final class JobRef {
        public String id;
        public long requestedAt;
        public boolean fullReload;
    }

    public static final class PollResponse {
        public String projectId;
        public Manifest manifest;
        public JobRef job;
    }

    public static final class FileEntry {
        public String path;
        public String sha256;
        public long size;
        public int revision;
    }

    public static final class Snapshot {
        public String snapshotId;
        public Manifest manifest;
        public List<FileEntry> files = new ArrayList<>();
    }

    public static final class FileContent {
        public String path;
        public String sha256;
        public String content;
        public int revision;
    }

    public static final class FilesResponse {
        public List<FileContent> files = new ArrayList<>();
    }

    public static final class Diagnostic {
        public String path;
        public Integer line;
        public String severity;
        public String message;

        public Diagnostic() {
        }

        public Diagnostic(String path, Integer line, String severity, String message) {
            this.path = path;
            this.line = line;
            this.severity = severity;
            this.message = message;
        }
    }

    public static final class ScriptResult {
        public String path;
        public String status;
        public String message;

        public ScriptResult() {
        }

        public ScriptResult(String path, String status) {
            this.path = path;
            this.status = status;
        }

        public ScriptResult(String path, String status, String message) {
            this.path = path;
            this.status = status;
            this.message = message;
        }
    }

    public static final class SyncResult {
        public boolean ok;
        public long startedAt;
        public long finishedAt;
        public long durationMs;
        public List<ScriptResult> scripts = new ArrayList<>();
        public List<Diagnostic> errors = new ArrayList<>();
        public List<Diagnostic> warnings = new ArrayList<>();
        public boolean reloaded;
        public boolean fullReload;
        public String mcVersion;
        public String skriptVersion;
        public String pluginVersion;
        /**
         * Command names the server command map reported after the reload.
         * Registration proof only, not execution proof. Null omits the field
         * (no reload happened or the command map was unavailable).
         */
        public List<String> registeredCommands;
    }

    public static final class ErrorBody {
        public String error;
        public String code;
    }

    // ── WebSocket console poll fallback ───────────────────────────────

    public static final class ConsolePollRequest {
        public String bootId;
        public long lastAckedSeq;
        public long leaseEpoch;
    }

    public static final class ConsoleCommand {
        public String commandId;
        public String command;
        public long leaseEpoch;
        public String bootId;
        public Long issuedAt;
    }

    public static final class ConsolePollResponse {
        public long leaseEpoch;
        public Long ackedSeq;
        public List<ConsoleCommand> commands = new ArrayList<>();
        public List<ConsoleRuleDto> rules = new ArrayList<>();
    }

    public static final class ConsoleRuleDto {
        public String id;
        public String pattern;
        public String action = "drop";
        public boolean enabled = true;
    }

    public static final class ConsoleAck {
        public String bootId;
        public long leaseEpoch;
        public String commandId;
        public String status;
        public String detail;
        public Integer tier;
        public Boolean selector;
        public String normalizedCommand;
    }
}
