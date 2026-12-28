package com.evoslabs.plugin.sync;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.CommandMap;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Captures command names the server reports as registered.
 *
 * <p>This is registration proof only, from the Bukkit command map. It never
 * executes a command. Any failure fails closed by returning null so the field
 * is omitted and the backend treats the probe as unavailable.</p>
 */
public final class RegisteredCommands {

    private static final int MAX_COMMANDS = 500;
    private static final int MAX_COMMAND_LENGTH = 120;

    private RegisteredCommands() {
    }

    /** Command names currently in the command map, or null when unavailable. */
    public static List<String> capture() {
        try {
            Server server = Bukkit.getServer();
            if (server == null) return null;
            CommandMap commandMap = server.getCommandMap();
            if (commandMap == null) return null;
            Map<String, ?> known = commandMap.getKnownCommands();
            if (known == null) return null;
            return normalize(known.keySet());
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Normalized, sorted, bounded command names. Matches the backend's
     * normalization: no leading slash, no "minecraft:" namespace, lowercase.
     * Other plugin namespaces are kept as-is so a namespaced-only registration
     * is not mistaken for a bare label.
     */
    static List<String> normalize(Collection<String> names) {
        if (names == null || names.isEmpty()) return List.of();
        Set<String> out = new TreeSet<>();
        for (String raw : names) {
            if (raw == null) continue;
            String name = raw.trim();
            if (name.startsWith("/")) name = name.substring(1).trim();
            if (name.regionMatches(true, 0, "minecraft:", 0, "minecraft:".length())) {
                name = name.substring("minecraft:".length()).trim();
            }
            name = name.toLowerCase(Locale.ROOT);
            if (name.isEmpty() || name.length() > MAX_COMMAND_LENGTH) continue;
            out.add(name);
        }
        List<String> sorted = new ArrayList<>(out);
        if (sorted.size() > MAX_COMMANDS) {
            return List.copyOf(sorted.subList(0, MAX_COMMANDS));
        }
        return List.copyOf(sorted);
    }
}
