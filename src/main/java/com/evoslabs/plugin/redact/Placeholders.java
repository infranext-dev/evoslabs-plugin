package com.evoslabs.plugin.redact;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Per-occurrence UUID placeholders. The token carries a random UUID only:
 * it never contains a secret hash, prefix, length, or other oracle.
 */
public final class Placeholders {
    public static final String PREFIX = "__EVOS_SECRET_";
    public static final String SUFFIX = "__";
    public static final Pattern TOKEN = Pattern.compile(
            "__EVOS_SECRET_[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}__");

    private Placeholders() {
    }

    public static String generate() {
        return PREFIX + UUID.randomUUID() + SUFFIX;
    }

    public static boolean isToken(String value) {
        return value != null && TOKEN.matcher(value).matches();
    }

    public static Optional<UUID> parseUuid(String token) {
        if (!isToken(token)) return Optional.empty();
        try {
            return Optional.of(UUID.fromString(token.substring(PREFIX.length(), token.length() - SUFFIX.length())));
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    /** Places a fresh UUID in the placeholder; never subject to guessing. */
    public static boolean isSelfConsistent(String token, String uuid) {
        return isToken(token) && token.equals(PREFIX + uuid + SUFFIX);
    }

    public static boolean containsPlaceholder(String text) {
        return text != null && TOKEN.matcher(text).find();
    }

    public static int countPrefixMarkers(String text) {
        int count = 0;
        int index = 0;
        while (text != null && (index = text.indexOf(PREFIX, index)) >= 0) {
            count++;
            index += PREFIX.length();
        }
        return count;
    }

    public static Matcher matcher(String text) {
        return TOKEN.matcher(text);
    }
}
