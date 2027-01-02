package com.evoslabs.plugin.console;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Classifies server console commands before execution.
 *
 * <p>Classification is token based, not substring based. Quoted text never
 * triggers wrapper unwrapping or selector detection, so messages such as
 * {@code say "run op Steve"} stay tier 1. Nested {@code execute ... run <op>}
 * wrappers are unwrapped to the command that actually runs, then the
 * classification is based on that inner command. Any Minecraft entity
 * selector outside message text raises the command to tier 3.</p>
 *
 * <p>Tiers: 1 = read-only/informational, 2 = mutating but bounded admin,
 * 3 = destructive, privileged, selector-driven, wrapper-only, or unknown.</p>
 */
public final class CommandClassifier {

    public static final int TIER_READ = 1;
    public static final int TIER_MUTATE = 2;
    public static final int TIER_DESTRUCTIVE = 3;
    public static final int MAX_WRAPPER_DEPTH = 8;

    private static final Pattern SELECTOR = Pattern.compile("@[aenprs](\\[[^\\]]*\\])?");

    private static final Set<String> TIER_READ_COMMANDS = Set.of(
            "list", "tps", "mspt", "version", "plugins", "help", "?",
            "seed", "ping", "say", "tell", "msg", "w", "me", "broadcast",
            "tellraw", "title"
    );

    private static final Set<String> TIER_DESTRUCTIVE_COMMANDS = Set.of(
            "op", "deop", "stop", "restart", "kill", "ban-ip", "pardon-ip",
            "save-off", "function", "execute"
    );

    private static final Set<String> TIER_MUTATE_COMMANDS = Set.of(
            "give", "tp", "teleport", "gamemode", "effect", "enchant",
            "experience", "xp", "summon", "setblock", "fill", "clone",
            "replaceitem", "item", "loot", "kick", "ban", "pardon",
            "whitelist", "reload", "time", "weather", "gamerule",
            "difficulty", "defaultgamemode", "spawnpoint", "setworldspawn",
            "worldborder", "save-all", "save-on", "datapack", "sk", "evos"
    );

    private static final Set<String> MESSAGE_COMMANDS = Set.of(
            "say", "broadcast", "me"
    );

    private static final Set<String> TARGET_THEN_MESSAGE_COMMANDS = Set.of(
            "tell", "msg", "w", "tellraw", "title"
    );

    private CommandClassifier() {
    }

    public record Classification(
            boolean valid,
            int tier,
            String category,
            String normalized,
            String unwrapped,
            List<String> wrappers,
            boolean selector,
            String reason
    ) {
        public static Classification invalid(String reason) {
            return new Classification(false, TIER_DESTRUCTIVE, "invalid", "", "",
                    List.of(), false, reason);
        }
    }

    public static Classification classify(String raw) {
        if (raw == null || raw.isBlank()) return Classification.invalid("empty command");
        String original = raw.trim();
        while (original.startsWith("/")) {
            original = original.substring(1).trim();
        }
        if (original.isEmpty()) return Classification.invalid("empty command");

        List<String> wrappers = new ArrayList<>();
        String current = original;
        for (int depth = 0; depth < MAX_WRAPPER_DEPTH; depth++) {
            List<Token> tokens = tokenize(current);
            if (tokens.isEmpty()) break;
            String firstName = unqualified(tokens.get(0).text);
            if (!firstName.equalsIgnoreCase("execute")) break;
            int runIndex = findUnquoted(tokens, "run", 1);
            if (runIndex < 0 || runIndex + 1 >= tokens.size()) break;
            wrappers.add("execute");
            current = current.substring(tokens.get(runIndex + 1).start).trim();
            while (current.startsWith("/")) current = current.substring(1).trim();
            if (current.isEmpty()) break;
        }
        List<Token> tokens = tokenize(current);
        if (tokens.isEmpty() || tokens.get(0).text.isBlank()) {
            return Classification.invalid("empty command");
        }

        String commandName = unqualified(tokens.get(0).text).toLowerCase(Locale.ROOT);
        String wrapped = current.trim();
        String normalized = normalizeSpacing(wrapped);
        int tier = baseTier(commandName, tokens);
        boolean selector = selectorPresent(original, tokens, commandName, wrapped);
        String reason = selector ? "selector" : wrappers.isEmpty() ? "base" : "unwrapped";
        if (selector) tier = TIER_DESTRUCTIVE;
        String category = tier == TIER_READ ? "read" : tier == TIER_MUTATE ? "mutate" : "destructive";
        return new Classification(true, tier, category, normalized, wrapped,
                List.copyOf(wrappers), selector, reason);
    }

    private static int baseTier(String commandName, List<Token> tokens) {
        if (TIER_DESTRUCTIVE_COMMANDS.contains(commandName)) return TIER_DESTRUCTIVE;
        if (commandName.equals("whitelist")) {
            String sub = arg(tokens, 1);
            return "list".equalsIgnoreCase(sub) ? TIER_READ : TIER_MUTATE;
        }
        if (commandName.equals("time")) {
            String sub = arg(tokens, 1);
            return "query".equalsIgnoreCase(sub) ? TIER_READ : TIER_MUTATE;
        }
        if (commandName.equals("sk")) {
            return TIER_MUTATE;
        }
        if (commandName.equals("evos")) {
            return TIER_READ;
        }
        if (TIER_READ_COMMANDS.contains(commandName)) return TIER_READ;
        if (TIER_MUTATE_COMMANDS.contains(commandName)) return TIER_MUTATE;
        // Unknown or unlisted commands fail closed.
        return TIER_DESTRUCTIVE;
    }

    private static String arg(List<Token> tokens, int index) {
        if (index < 0 || index >= tokens.size()) return "";
        return tokens.get(index).quoted ? "" : tokens.get(index).text;
    }

    /**
     * Scans tokens outside quotes for a selector. Wrapper arguments before the
     * inner command count. Message text of chat/title commands is ignored so
     * {@code say @a hello} is not misclassified as entity selection.
     */
    private static boolean selectorPresent(String original, List<Token> innerTokens,
                                           String innerCommand, String wrapped) {
        List<Token> outer = tokenize(original);
        int innerStart = original.lastIndexOf(wrapped);
        int innerIndex = -1;
        if (innerStart >= 0) {
            for (int i = 0; i < outer.size(); i++) {
                if (outer.get(i).start == innerStart) {
                    innerIndex = i;
                    break;
                }
            }
        }
        int skipFrom = -1;
        if (innerIndex >= 0) {
            if (MESSAGE_COMMANDS.contains(innerCommand)) {
                skipFrom = innerIndex + 1;
            } else if (TARGET_THEN_MESSAGE_COMMANDS.contains(innerCommand)) {
                skipFrom = innerIndex + 2;
            }
        }
        for (int i = 0; i < outer.size(); i++) {
            if (skipFrom >= 0 && i >= skipFrom) break;
            Token token = outer.get(i);
            if (token.quoted) continue;
            if (SELECTOR.matcher(token.text).matches()) return true;
        }
        return false;
    }

    private static String normalizeSpacing(String value) {
        StringBuilder out = new StringBuilder(value.length());
        boolean pendingSpace = false;
        boolean quoted = false;
        char quoteChar = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (quoted) {
                out.append(c);
                if (c == '\\' && i + 1 < value.length()) {
                    out.append(value.charAt(++i));
                } else if (c == quoteChar) {
                    quoted = false;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                if (pendingSpace) {
                    out.append(' ');
                    pendingSpace = false;
                }
                quoted = true;
                quoteChar = c;
                out.append(c);
            } else if (Character.isWhitespace(c)) {
                pendingSpace = out.length() > 0;
            } else {
                if (pendingSpace) {
                    out.append(' ');
                    pendingSpace = false;
                }
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String unqualified(String token) {
        if (token == null) return "";
        String lower = token.toLowerCase(Locale.ROOT);
        if (lower.startsWith("minecraft:")) return token.substring("minecraft:".length());
        if (lower.startsWith("bukkit:")) return token.substring("bukkit:".length());
        return token;
    }

    private static int findUnquoted(List<Token> tokens, String word, int from) {
        for (int i = from; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (!token.quoted && token.text.equalsIgnoreCase(word)) return i;
        }
        return -1;
    }

    static List<Token> tokenize(String input) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        int length = input.length();
        while (i < length) {
            while (i < length && Character.isWhitespace(input.charAt(i))) i++;
            if (i >= length) break;
            int start = i;
            char first = input.charAt(i);
            if (first == '"' || first == '\'') {
                char quote = first;
                StringBuilder text = new StringBuilder();
                i++;
                boolean closed = false;
                while (i < length) {
                    char c = input.charAt(i);
                    if (c == '\\' && i + 1 < length) {
                        text.append(input.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    if (c == quote) {
                        i++;
                        closed = true;
                        break;
                    }
                    text.append(c);
                    i++;
                }
                tokens.add(new Token(text.toString(), true, start, i, quote, closed));
            } else {
                while (i < length && !Character.isWhitespace(input.charAt(i))) i++;
                tokens.add(new Token(input.substring(start, i), false, start, i, (char) 0, true));
            }
        }
        return tokens;
    }

    record Token(String text, boolean quoted, int start, int end, char quote, boolean closed) {
    }
}
