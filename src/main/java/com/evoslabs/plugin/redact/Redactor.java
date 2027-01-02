package com.evoslabs.plugin.redact;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Five-layer in-plugin redactor.
 *
 * <p>Layers, in precedence order: key-name values, known secret formats,
 * JDBC/webhook/rcon URLs and passwords, high-entropy hex strings, and player
 * IP addresses (IPv4 and IPv6). Every occurrence gets its own random UUID
 * placeholder; plaintext goes only to the encrypted vault. Files whose
 * secret character ratio exceeds 40% yield metadata only.</p>
 */
public final class Redactor {
    public static final double METADATA_ONLY_THRESHOLD = 0.40;
    public static final int MIN_HEX_LENGTH = 32;
    public static final double MIN_HEX_ENTROPY = 3.0;
    public static final int MIN_HEX_DISTINCT = 8;

    private static final Pattern KEY = Pattern.compile(
            "[\"']?([A-Za-z0-9_.-]+)[\"']?(\\s*[:=]\\s*)");
    private static final Pattern PRIVATE_KEY_BLOCK = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern BEARER = Pattern.compile(
            "(?i)\\b(?:Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern URL_CREDENTIALS = Pattern.compile(
            "(?i)\\b([a-z][a-z0-9+.-]*://)([^/\\s:@]*:[^/\\s@]+)@");
    private static final Pattern KNOWN_FORMAT = Pattern.compile(
            "gh[pousr]_[A-Za-z0-9]{36,}"
                    + "|github_pat_[A-Za-z0-9_]{22,}"
                    + "|xox[abprs]-[A-Za-z0-9-]{10,}"
                    + "|(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}"
                    + "|sk-(?:proj-|svcacct-)?[A-Za-z0-9_-]{20,}"
                    + "|AIza[0-9A-Za-z_-]{35}"
                    + "|SG\\.[A-Za-z0-9_-]{22}\\.[A-Za-z0-9_-]{43}"
                    + "|SK[0-9a-fA-F]{32}"
                    + "|[MN][A-Za-z\\d]{23}\\.[\\w-]{6}\\.[\\w-]{27,}"
                    + "|eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"
                    + "|AKIA[0-9A-Z]{16}"
                    + "|ASIA[0-9A-Z]{16}");
    private static final Pattern DISCORD_WEBHOOK = Pattern.compile(
            "https?://(?:(?:ptb|canary)\\.)?discord(?:app)?\\.com/api/webhooks/\\d+/[A-Za-z0-9_-]+");
    private static final Pattern SLACK_WEBHOOK = Pattern.compile(
            "https://hooks\\.slack\\.com/services/T[A-Z0-9]+/B[A-Z0-9]+/[A-Za-z0-9]+");
    private static final Pattern JDBC = Pattern.compile(
            "(?i)jdbc:[a-z0-9]+:[^\\s\"'`<>]+");
    private static final Pattern CREDENTIAL_URI = Pattern.compile(
            "(?i)\\b(?:mongodb(?:\\+srv)?|redis(?:s)?|postgres(?:ql)?|mysql|mariadb|amqp(?:s)?)://[^\\s\"'`]+");
    private static final Pattern GENERIC_WEBHOOK = Pattern.compile(
            "(?i)https?://[^\\s\"'`]+/(?:webhooks?|services|hooks?|integrations)/[^\\s\"'`]+");
    private static final Pattern RCON_CREDENTIAL = Pattern.compile(
            "(?i)\\brcon[._-]?(?:password|passwd|pass|secret|key)\\b\\s*[:=]\\s*\\S+");
    private static final Pattern HEX = Pattern.compile(
            "(?<![0-9A-Fa-f])[0-9A-Fa-f]{32,}(?![0-9A-Fa-f])");
    private static final Pattern IPV4 = Pattern.compile(
            "(?<![0-9A-Za-z.])(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?![0-9A-Za-z.])");
    private static final Pattern IPV6_FULL = Pattern.compile(
            "(?<![0-9A-Za-z:])(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}(?![0-9A-Za-z:])");
    private static final Pattern IPV6_COMPRESSED = Pattern.compile(
            "(?<![0-9A-Za-z:])(?:(?:[0-9A-Fa-f]{1,4}:){1,7}:(?:[0-9A-Fa-f]{1,4}(?::[0-9A-Fa-f]{1,4}){0,6})?"
                    + "|:(?::[0-9A-Fa-f]{1,4}){1,7})(?![0-9A-Za-z:])");

    private final Vault vault;

    public Redactor(Vault vault) {
        this.vault = vault;
    }

    public RedactionResult redact(String path, String content) {
        String current = content == null ? "" : content;
        List<String> placeholders = new ArrayList<>();
        Map<SecretCategory, Integer> counts = new EnumMap<>(SecretCategory.class);
        int[] secretChars = {0};

        // Structured URIs run first so a key-name match inside a JDBC query
        // cannot split one secret into two overlapping placeholders.
        current = applyJdbcWebhookRcon(path, current, placeholders, counts, secretChars);
        current = applyKeyName(path, current, placeholders, counts, secretChars);
        current = applyRegexLayer(path, current, PRIVATE_KEY_BLOCK, SecretCategory.KNOWN_FORMAT,
                placeholders, counts, secretChars, -1);
        current = applyRegexLayer(path, current, DISCORD_WEBHOOK, SecretCategory.KNOWN_FORMAT,
                placeholders, counts, secretChars, -1);
        current = applyRegexLayer(path, current, SLACK_WEBHOOK, SecretCategory.KNOWN_FORMAT,
                placeholders, counts, secretChars, -1);
        current = applyRegexLayer(path, current, KNOWN_FORMAT, SecretCategory.KNOWN_FORMAT,
                placeholders, counts, secretChars, -1);
        current = applyRegexLayer(path, current, BEARER, SecretCategory.KNOWN_FORMAT,
                placeholders, counts, secretChars, -1);
        current = applyRegexLayer(path, current, URL_CREDENTIALS, SecretCategory.KNOWN_FORMAT,
                placeholders, counts, secretChars, 2);
        current = applyEntropy(path, current, placeholders, counts, secretChars);
        current = applyIps(path, current, placeholders, counts, secretChars);

        double ratio = content == null || content.isEmpty()
                ? 0.0
                : (double) secretChars[0] / (double) content.length();
        boolean metadataOnly = ratio > METADATA_ONLY_THRESHOLD;

        if (vault != null) {
            vault.recordExpected(path, metadataOnly ? List.of() : placeholders);
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("path", path);
        metadata.put("bytes", content == null ? 0 : content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        metadata.put("secretCount", placeholders.size());
        metadata.put("secretCategories", counts.toString());
        metadata.put("metadataOnly", metadataOnly);
        metadata.put("ratioBucket", metadataOnly ? ">0.40" : "<=0.40");

        return new RedactionResult(path, metadataOnly, current, placeholders, counts, ratio, metadata);
    }

    // ── layer 1: key-name values ─────────────────────────────────────

    private String applyKeyName(
            String path,
            String text,
            List<String> placeholders,
            Map<SecretCategory, Integer> counts,
            int[] secretChars
    ) {
        Matcher matcher = KEY.matcher(text);
        List<Range> ranges = new ArrayList<>();
        List<String> plaintext = new ArrayList<>();
        while (matcher.find()) {
            String key = matcher.group(1);
            if (!isSensitiveKey(key)) continue;
            int valueStart = matcher.end();
            if (valueStart >= text.length()) continue;
            char first = text.charAt(valueStart);
            if (first == '\n' || first == '\r') continue;
            int valueEnd;
            if (first == '"' || first == '\'') {
                valueEnd = closingQuote(text, valueStart + 1, first);
                if (valueEnd < 0) continue;
                if (valueEnd == valueStart + 1) continue;
                valueStart = valueStart + 1;
            } else {
                int lineEnd = text.indexOf('\n', valueStart);
                if (lineEnd < 0) lineEnd = text.length();
                valueEnd = lineEnd;
                while (valueEnd > valueStart
                        && (text.charAt(valueEnd - 1) == ' ' || text.charAt(valueEnd - 1) == '\t'
                        || text.charAt(valueEnd - 1) == '\r')) {
                    valueEnd--;
                }
                if (valueEnd <= valueStart) continue;
            }
            String value = text.substring(valueStart, valueEnd).trim();
            if (value.isEmpty()) continue;
            if (Placeholders.TOKEN.matcher(value).matches()) continue;
            ranges.add(new Range(valueStart, valueEnd, SecretCategory.KEY_NAME));
            plaintext.add(text.substring(valueStart, valueEnd));
        }
        return rebuild(text, path, ranges, plaintext, placeholders, counts, secretChars);
    }

    private static int closingQuote(String text, int from, char quote) {
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == quote) return i;
            if (c == '\n' || c == '\r') return -1;
        }
        return -1;
    }

    static boolean isSensitiveKey(String rawKey) {
        String key = rawKey.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "").replace(".", "");
        if (key.isEmpty()) return false;
        for (String word : new String[]{
                "password", "passwd", "passphrase", "pwd", "secret", "token",
                "apikey", "accesskey", "privatekey", "credential", "authorization",
                "sessionkey", "signingkey", "encryptionkey", "dsn", "webhook",
                "connectionstring"}) {
            if (key.equals(word) || key.endsWith(word)) return true;
        }
        if (key.equals("auth") || key.endsWith("auth")) return true;
        return key.equals("rcon") || key.endsWith("rcon") || key.contains("rconpassword");
    }

    // ── layers 2/4 helpers ──────────────────────────────────────────

    private String applyRegexLayer(
            String path,
            String text,
            Pattern pattern,
            SecretCategory category,
            List<String> placeholders,
            Map<SecretCategory, Integer> counts,
            int[] secretChars,
            int group
    ) {
        List<Range> existing = placeholderRanges(text);
        Matcher matcher = pattern.matcher(text);
        List<Range> ranges = new ArrayList<>();
        while (matcher.find()) {
            int start = group < 0 ? matcher.start() : matcher.start(group);
            int end = group < 0 ? matcher.end() : matcher.end(group);
            if (start < 0 || end <= start) continue;
            Range candidate = new Range(start, end, category);
            if (overlapsAny(candidate, existing) || overlapsAny(candidate, ranges)) continue;
            ranges.add(candidate);
        }
        return rebuild(text, path, ranges, null, placeholders, counts, secretChars);
    }

    private String applyJdbcWebhookRcon(
            String path,
            String text,
            List<String> placeholders,
            Map<SecretCategory, Integer> counts,
            int[] secretChars
    ) {
        String current = applyRegexLayer(path, text, JDBC, SecretCategory.JDBC_WEBHOOK_RCON,
                placeholders, counts, secretChars, -1);
        current = applyRegexLayer(path, current, CREDENTIAL_URI, SecretCategory.JDBC_WEBHOOK_RCON,
                placeholders, counts, secretChars, -1);
        current = applyRegexLayer(path, current, GENERIC_WEBHOOK, SecretCategory.JDBC_WEBHOOK_RCON,
                placeholders, counts, secretChars, -1);
        current = applyRegexLayer(path, current, RCON_CREDENTIAL, SecretCategory.JDBC_WEBHOOK_RCON,
                placeholders, counts, secretChars, -1);
        return current;
    }

    private String applyEntropy(
            String path,
            String text,
            List<String> placeholders,
            Map<SecretCategory, Integer> counts,
            int[] secretChars
    ) {
        List<Range> existing = placeholderRanges(text);
        Matcher matcher = HEX.matcher(text);
        List<Range> ranges = new ArrayList<>();
        while (matcher.find()) {
            String candidate = matcher.group();
            if (!isHighEntropyHex(candidate)) continue;
            Range range = new Range(matcher.start(), matcher.end(), SecretCategory.ENTROPY);
            if (overlapsAny(range, existing)) continue;
            ranges.add(range);
        }
        return rebuild(text, path, ranges, null, placeholders, counts, secretChars);
    }

    /** Fixed hex entropy threshold, secondary to key-name/format layers. */
    public static boolean isHighEntropyHex(String candidate) {
        if (candidate == null || candidate.length() < MIN_HEX_LENGTH) return false;
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        if (isRepeatedPattern(candidate)) return false;
        return shannonEntropy(candidate) >= MIN_HEX_ENTROPY
                && distinctChars(candidate) >= MIN_HEX_DISTINCT;
    }

    static double shannonEntropy(String value) {
        if (value.isEmpty()) return 0.0;
        int[] frequencies = new int[256];
        for (int i = 0; i < value.length(); i++) {
            frequencies[value.charAt(i) & 0xff]++;
        }
        double entropy = 0.0;
        for (int frequency : frequencies) {
            if (frequency == 0) continue;
            double p = (double) frequency / value.length();
            entropy -= p * (Math.log(p) / Math.log(2.0));
        }
        return entropy;
    }

    private static int distinctChars(String value) {
        boolean[] seen = new boolean[256];
        int count = 0;
        for (int i = 0; i < value.length(); i++) {
            int index = value.charAt(i) & 0xff;
            if (!seen[index]) {
                seen[index] = true;
                count++;
            }
        }
        return count;
    }

    private static boolean isRepeatedPattern(String value) {
        int length = value.length();
        for (int period = 1; period <= length / 2; period++) {
            if (length % period != 0) continue;
            boolean same = true;
            for (int i = period; i < length; i++) {
                if (value.charAt(i) != value.charAt(i - period)) {
                    same = false;
                    break;
                }
            }
            if (same) return true;
        }
        return false;
    }

    private String applyIps(
            String path,
            String text,
            List<String> placeholders,
            Map<SecretCategory, Integer> counts,
            int[] secretChars
    ) {
        List<Range> existing = placeholderRanges(text);
        List<Range> ranges = new ArrayList<>();
        for (Pattern pattern : new Pattern[]{IPV4, IPV6_FULL, IPV6_COMPRESSED}) {
            Matcher matcher = pattern.matcher(text);
            while (matcher.find()) {
                Range range = new Range(matcher.start(), matcher.end(), SecretCategory.IP);
                if (overlapsAny(range, existing) || overlapsAny(range, ranges)) continue;
                ranges.add(range);
            }
        }
        ranges.sort(Comparator.comparingInt(Range::start));
        return rebuild(text, path, ranges, null, placeholders, counts, secretChars);
    }

    // ── placeholder rebuilding ──────────────────────────────────────

    private String rebuild(
            String text,
            String path,
            List<Range> ranges,
            List<String> prefetchedPlaintext,
            List<String> placeholders,
            Map<SecretCategory, Integer> counts,
            int[] secretChars
    ) {
        if (ranges.isEmpty()) return text;
        List<Range> sorted = new ArrayList<>(ranges);
        sorted.sort(Comparator.comparingInt(Range::start));
        StringBuilder out = new StringBuilder(text.length() + sorted.size() * 24);
        int cursor = 0;
        for (int i = 0; i < sorted.size(); i++) {
            Range range = sorted.get(i);
            if (range.start() < cursor) continue;
            out.append(text, cursor, range.start());
            String plaintext = prefetchedPlaintext != null && i < prefetchedPlaintext.size()
                    ? prefetchedPlaintext.get(i)
                    : text.substring(range.start(), range.end());
            String placeholder = Placeholders.generate();
            if (vault != null) {
                vault.store(path, placeholder, plaintext);
            }
            placeholders.add(placeholder);
            counts.merge(range.category(), 1, Integer::sum);
            secretChars[0] += plaintext.length();
            out.append(placeholder);
            cursor = range.end();
        }
        out.append(text, cursor, text.length());
        return out.toString();
    }

    private static List<Range> placeholderRanges(String text) {
        List<Range> ranges = new ArrayList<>();
        Matcher matcher = Placeholders.TOKEN.matcher(text);
        while (matcher.find()) {
            ranges.add(new Range(matcher.start(), matcher.end(), null));
        }
        return ranges;
    }

    private static boolean overlapsAny(Range candidate, List<Range> ranges) {
        for (Range range : ranges) {
            if (candidate.start() < range.end() && range.start() < candidate.end()) return true;
        }
        return false;
    }

    private record Range(int start, int end, SecretCategory category) {
    }
}
