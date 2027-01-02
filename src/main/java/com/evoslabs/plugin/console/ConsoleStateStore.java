package com.evoslabs.plugin.console;

import com.evoslabs.plugin.util.AtomicFiles;
import com.evoslabs.plugin.util.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Durable console state in {@code plugins/EvosLabs/console-state.json}.
 *
 * <p>Persisted rules: the last accepted lease epoch, a bounded ordered list of
 * processed command ids (marked {@code started} before dispatch so a crash or
 * duplicate delivery can never execute the same command id twice), and
 * persisted console capture rules. Not persisted: the per-process
 * {@code bootId}, the sequence counter (starts at 1 on each boot), and the
 * in-memory outbound ring buffer (backfill only spans one boot).</p>
 */
public final class ConsoleStateStore {

    public static final int MAX_PROCESSED_COMMANDS = 1024;

    public static final class ConsoleState {
        public int version = 1;
        public long leaseEpoch;
        public List<ProcessedCommand> processedCommands = new ArrayList<>();
        public List<ConsoleProtocol.ConsoleRule> rules = new ArrayList<>();
    }

    public static final class ProcessedCommand {
        public String id;
        public String status;
        public String detail;
        public Integer tier;
        public long at;

        public ProcessedCommand() {
        }

        public ProcessedCommand(String id, String status, String detail, Integer tier, long at) {
            this.id = id;
            this.status = status;
            this.detail = detail;
            this.tier = tier;
            this.at = at;
        }
    }

    private final Path file;
    private final Logger logger;
    private ConsoleState state;

    public ConsoleStateStore(Path dataFolder) {
        this(dataFolder, Logger.getAnonymousLogger());
    }

    public ConsoleStateStore(Path dataFolder, Logger logger) {
        this.file = dataFolder.resolve("console-state.json");
        this.logger = logger == null ? Logger.getAnonymousLogger() : logger;
    }

    public Path file() {
        return file;
    }

    private synchronized ConsoleState loaded() {
        if (state != null) return state;
        state = new ConsoleState();
        if (!Files.isRegularFile(file)) return state;
        try {
            ConsoleState parsed = Json.gson().fromJson(Files.readString(file), ConsoleState.class);
            if (parsed != null) {
                if (parsed.processedCommands == null) parsed.processedCommands = new ArrayList<>();
                if (parsed.rules == null) parsed.rules = new ArrayList<>();
                state = parsed;
            }
        } catch (Exception exception) {
            try {
                Path broken = file.resolveSibling(file.getFileName()
                        + ".corrupt-" + System.currentTimeMillis());
                Files.move(file, broken, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // The next save overwrites it.
            }
        }
        return state;
    }

    private void save() {
        try {
            AtomicFiles.writeString(file, Json.gson().toJson(loaded()));
        } catch (IOException exception) {
            logger.log(Level.WARNING, "Could not save console state: " + exception.getMessage());
        }
    }

    public synchronized long leaseEpoch() {
        return loaded().leaseEpoch;
    }

    /**
     * Accepts a server lease epoch only when it is not older than the
     * persisted epoch. Returns true when the epoch is now active.
     */
    public synchronized boolean acceptLease(long epoch) {
        ConsoleState current = loaded();
        if (epoch <= 0L) return false;
        if (epoch < current.leaseEpoch) return false;
        if (epoch > current.leaseEpoch) {
            current.leaseEpoch = epoch;
            save();
        }
        return true;
    }

    public synchronized ProcessedCommand findProcessed(String commandId) {
        if (commandId == null) return null;
        for (ProcessedCommand command : loaded().processedCommands) {
            if (command != null && commandId.equals(command.id)) return command;
        }
        return null;
    }

    /**
     * Atomically records a command id as started before dispatch and persists
     * it. Returns false when the id was already recorded, so only one caller
     * can ever execute a given command id.
     */
    public synchronized boolean markStarted(String commandId, int tier, long at) {
        if (commandId == null || commandId.isBlank()) return false;
        ConsoleState current = loaded();
        for (ProcessedCommand command : current.processedCommands) {
            if (command != null && commandId.equals(command.id)) return false;
        }
        current.processedCommands.add(new ProcessedCommand(
                commandId, "started", "", tier, at));
        while (current.processedCommands.size() > MAX_PROCESSED_COMMANDS) {
            current.processedCommands.remove(0);
        }
        save();
        return true;
    }

    public synchronized void complete(String commandId, String status, String detail, Integer tier, long at) {
        if (commandId == null) return;
        ConsoleState current = loaded();
        for (ProcessedCommand command : current.processedCommands) {
            if (command != null && commandId.equals(command.id)) {
                command.status = status;
                command.detail = detail;
                if (tier != null) command.tier = tier;
                command.at = at;
                save();
                return;
            }
        }
    }

    public synchronized List<ConsoleProtocol.ConsoleRule> rules() {
        return List.copyOf(loaded().rules);
    }

    public synchronized void setRules(List<ConsoleProtocol.ConsoleRule> rules) {
        ConsoleState current = loaded();
        current.rules = rules == null ? new ArrayList<>() : new ArrayList<>(rules);
        save();
    }

    public synchronized boolean isDropped(String level, String message, String loggerName) {
        String haystack = (level == null ? "" : level) + " "
                + (loggerName == null ? "" : loggerName) + " "
                + (message == null ? "" : message);
        for (ConsoleProtocol.ConsoleRule rule : loaded().rules) {
            if (rule == null || !rule.enabled || rule.pattern == null || rule.pattern.isBlank()) continue;
            if (!"drop".equalsIgnoreCase(rule.action)) continue;
            try {
                if (java.util.regex.Pattern.compile(rule.pattern).matcher(haystack).find()) {
                    return true;
                }
            } catch (RuntimeException invalidPattern) {
                // A bad persisted rule never drops all console output.
            }
        }
        return false;
    }

    /** Persists the in-memory state immediately; used after imports/tests. */
    public synchronized void saveNow() {
        save();
    }

    public synchronized void clear() {
        state = new ConsoleState();
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // Best effort.
        }
    }
}
