package com.evoslabs.plugin.redact;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Validates a redacted write before placeholders are restored for disk.
 *
 * <p>Validation is multiset based: every placeholder must be a valid token
 * owned by the same file, and its occurrence count may not exceed the
 * expected multiset from the last redacted baseline. Unknown, duplicated,
 * moved and cross-file placeholders are rejected.</p>
 */
public final class WriteValidator {
    private final Vault vault;

    public WriteValidator(Vault vault) {
        this.vault = vault;
    }

    public record Result(boolean valid, String code, String reason, String restoredContent) {
        public static Result accept(String restoredContent) {
            return new Result(true, "OK", "", restoredContent);
        }

        public static Result reject(String code, String reason) {
            return new Result(false, code, reason, null);
        }
    }

    public Result validate(String path, String submitted) {
        if (path == null || submitted == null) {
            return Result.reject("INVALID_WRITE", "path and content are required");
        }
        int prefixCount = Placeholders.countPrefixMarkers(submitted);
        List<String> tokens = new java.util.ArrayList<>();
        var matcher = Placeholders.matcher(submitted);
        while (matcher.find()) {
            tokens.add(matcher.group());
        }
        if (prefixCount != tokens.size()) {
            return Result.reject("UNKNOWN_PLACEHOLDER", "malformed or unknown placeholder token");
        }

        Map<String, Integer> submittedCounts = new HashMap<>();
        for (String token : tokens) {
            submittedCounts.merge(token, 1, Integer::sum);
        }
        Map<String, Integer> expectedCounts = new HashMap<>();
        for (String token : vault.expected(path)) {
            expectedCounts.merge(token, 1, Integer::sum);
        }

        for (Map.Entry<String, Integer> entry : submittedCounts.entrySet()) {
            String token = entry.getKey();
            String owner = vault.ownerOf(token);
            if (owner == null) {
                return Result.reject("UNKNOWN_PLACEHOLDER", "placeholder is not in the vault");
            }
            if (!owner.equals(path)) {
                return Result.reject("CROSS_FILE_PLACEHOLDER", "placeholder belongs to another file");
            }
            int allowedCount = expectedCounts.getOrDefault(token, 0);
            if (entry.getValue() > allowedCount) {
                return Result.reject("MOVED_PLACEHOLDER",
                        "placeholder count exceeds the redacted baseline; moved or duplicated");
            }
        }

        String restored = restore(path, submitted);
        if (restored == null) {
            return Result.reject("UNKNOWN_PLACEHOLDER", "placeholder could not be restored");
        }
        return Result.accept(restored);
    }

    /** Restores placeholders in a validated redacted string. Null on missing/cross-file. */
    public String restore(String path, String redacted) {
        var matcher = Placeholders.matcher(redacted);
        StringBuilder out = new StringBuilder(redacted.length());
        int cursor = 0;
        while (matcher.find()) {
            String token = matcher.group();
            String plaintext = vault.restore(path, token);
            if (plaintext == null) return null;
            out.append(redacted, cursor, matcher.start());
            out.append(plaintext);
            cursor = matcher.end();
        }
        out.append(redacted, cursor, redacted.length());
        return out.toString();
    }
}
