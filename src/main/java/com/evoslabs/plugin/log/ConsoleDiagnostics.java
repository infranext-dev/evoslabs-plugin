package com.evoslabs.plugin.log;

import com.evoslabs.plugin.skript.SkriptBridge;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Best-effort attribution of console lines to managed script paths. */
public final class ConsoleDiagnostics {

    private static final Pattern FILE_IN_PARENS = Pattern.compile("\\(([^()]+\\.(?:sk|skript))\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILE_IN_BRACKETS = Pattern.compile("\\[([^\\[\\]]+\\.(?:sk|skript))]", Pattern.CASE_INSENSITIVE);
    private static final Pattern LINE_NUMBER = Pattern.compile("(?i)\\bline\\s+(\\d+)");

    private ConsoleDiagnostics() {
    }

    public static List<SkriptBridge.Diagnostic> from(
            List<ConsoleCapture.Line> lines,
            List<String> managedPaths,
            Path managedRoot
    ) {
        Set<String> seen = new LinkedHashSet<>();
        List<SkriptBridge.Diagnostic> out = new ArrayList<>();
        for (ConsoleCapture.Line line : lines) {
            if (!mentionsSkript(line)) continue;
            String message = stripSkriptPrefix(line.message()).trim();
            if (message.isEmpty()) continue;
            String path = attributePath(message, managedPaths);
            Integer lineNumber = lineNumber(message);
            String severity = line.level().intValue() >= java.util.logging.Level.SEVERE.intValue()
                    ? "error"
                    : "warning";
            String key = severity + "|" + path + "|" + lineNumber + "|" + message;
            if (!seen.add(key)) continue;
            out.add(new SkriptBridge.Diagnostic(path, lineNumber, severity, message));
        }
        return out;
    }

    private static boolean mentionsSkript(ConsoleCapture.Line line) {
        String logger = line.logger() == null ? "" : line.logger().toLowerCase(Locale.ROOT);
        String message = line.message() == null ? "" : line.message();
        return logger.contains("skript")
                || message.contains("[Skript]")
                || message.toLowerCase(Locale.ROOT).contains("skript")
                || FILE_IN_PARENS.matcher(message).find()
                || FILE_IN_BRACKETS.matcher(message).find();
    }

    private static String stripSkriptPrefix(String message) {
        return message.replaceFirst("^\\s*\\[Skript]\\s*", "");
    }

    /**
     * Prefer a full project path in the message, then a unique file name.
     * Collisions across folders are reported unattributed rather than guessed.
     */
    private static String attributePath(String message, List<String> managedPaths) {
        for (String path : managedPaths) {
            if (message.contains(path)) return path;
        }
        for (Pattern pattern : List.of(FILE_IN_PARENS, FILE_IN_BRACKETS)) {
            Matcher matcher = pattern.matcher(message);
            while (matcher.find()) {
                String candidate = matcher.group(1).replace('\\', '/');
                for (String path : managedPaths) {
                    if (path.equals(candidate) || path.endsWith("/" + candidate)) return path;
                }
                String fileName = candidate.contains("/")
                        ? candidate.substring(candidate.lastIndexOf('/') + 1)
                        : candidate;
                List<String> matches = managedPaths.stream()
                        .filter(path -> path.endsWith("/" + fileName) || path.equals(fileName))
                        .toList();
                if (matches.size() == 1) return matches.getFirst();
            }
        }
        return null;
    }

    private static Integer lineNumber(String message) {
        Matcher matcher = LINE_NUMBER.matcher(message);
        if (!matcher.find()) return null;
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
