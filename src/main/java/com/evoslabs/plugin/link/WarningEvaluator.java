package com.evoslabs.plugin.link;

import com.evoslabs.plugin.api.ApiTypes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The same checks the backend runs, available in game.
 *
 * The backend owns the authoritative warnings shown on the dashboard; this
 * copy exists so `/evos status` can explain drift when the dashboard is not
 * open, without another request.
 */
public final class WarningEvaluator {

    private WarningEvaluator() {
    }

    public static List<ApiTypes.Warning> evaluate(
            ApiTypes.Manifest manifest,
            ApiTypes.ServerInfo info
    ) {
        List<ApiTypes.Warning> warnings = new ArrayList<>();
        if (manifest == null) return warnings;

        if (info.skriptVersion == null) {
            warnings.add(warning("skript_missing", "error",
                    "Skript is not installed on this server. Install Skript before loading scripts."));
        } else if (!skriptLineMatches(manifest.skriptVersion, info.skriptVersion)) {
            warnings.add(warning("skript_mismatch", "warning",
                    "The project targets Skript " + manifest.skriptVersion
                            + ", but the server runs " + info.skriptVersion + "."));
        }

        if (!canonical(manifest.mcVersion).equals(canonical(info.mcVersion))) {
            warnings.add(warning("mc_mismatch", "warning",
                    "The project targets Minecraft " + manifest.mcVersion
                            + ", but the server runs " + info.mcVersion + "."));
        }

        if (manifest.fork != null && !manifest.fork.equalsIgnoreCase(info.fork)) {
            warnings.add(warning("fork_mismatch", "warning",
                    "The project targets " + manifest.fork + ", but the server runs " + info.fork + "."));
        }

        Set<String> installed = new HashSet<>();
        if (info.addons != null) {
            for (String addon : info.addons) installed.add(key(addon));
        }
        if (manifest.addons != null) {
            for (String addon : manifest.addons) {
                if (!installed.contains(key(addon))) {
                    warnings.add(warning("addon_missing", "warning",
                            "The project uses " + addon + ", but that addon is not installed on the server."));
                }
            }
        }
        return warnings;
    }

    private static ApiTypes.Warning warning(String code, String severity, String message) {
        ApiTypes.Warning warning = new ApiTypes.Warning();
        warning.code = code;
        warning.severity = severity;
        warning.message = message;
        return warning;
    }

    private static String key(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static String canonical(String value) {
        if (value == null) return "";
        String[] parts = value.trim().replaceFirst("^[vV]", "").split("\\.");
        List<Integer> numbers = new ArrayList<>();
        for (String part : parts) {
            String digits = part.replaceAll("[^0-9].*$", "");
            if (digits.isEmpty()) continue;
            try {
                numbers.add(Integer.parseInt(digits));
            } catch (NumberFormatException ignored) {
                // Ignore a suffix that is not a number.
            }
        }
        while (numbers.size() > 1 && numbers.getLast() == 0) numbers.removeLast();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < numbers.size(); i++) {
            if (i > 0) out.append('.');
            out.append(numbers.get(i));
        }
        return out.toString();
    }

    private static boolean skriptLineMatches(String projectLine, String actual) {
        if (projectLine == null) return true;
        String expected = canonical(projectLine);
        String running = canonical(actual);
        return running.equals(expected) || running.startsWith(expected + ".");
    }
}
