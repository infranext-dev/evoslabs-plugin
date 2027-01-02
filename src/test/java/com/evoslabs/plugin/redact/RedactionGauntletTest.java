package com.evoslabs.plugin.redact;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 500-fixture redaction gauntlet: 400 secret fixtures across all five layers
 * and 100 benign false-positive fixtures. Recall must be at least 99.5% and
 * benign fixtures must pass through unchanged.
 */
class RedactionGauntletTest {
    private static final int EXPECTED_FIXTURES = 500;
    private static final double MIN_RECALL = 0.995;

    private record Fixture(String id, boolean secret, String category, List<String> canaries, String input) {
    }

    @Test
    void gauntletMeetsRecallAndFalsePositiveGate() throws IOException {
        List<Fixture> fixtures = load();
        assertEquals(EXPECTED_FIXTURES, fixtures.size(), "gauntlet must contain exactly 500 fixtures");

        int secretFixtures = 0;
        int recalled = 0;
        int safeFixtures = 0;
        int safePreserved = 0;
        List<String> failures = new ArrayList<>();
        InMemoryVault vault = new InMemoryVault();
        Redactor redactor = new Redactor(vault);

        for (Fixture fixture : fixtures) {
            RedactionResult result = redactor.redact("gauntlet/" + fixture.id() + ".txt", fixture.input());
            if (fixture.secret()) {
                secretFixtures++;
                String redacted = result.content().orElseThrow(
                        () -> new AssertionError("secret fixture became metadata-only: " + fixture.id()));
                boolean leaked = false;
                for (String canary : fixture.canaries()) {
                    if (redacted.contains(canary) || result.metadata().toString().contains(canary)) {
                        leaked = true;
                        failures.add(fixture.id() + " [" + fixture.category() + "] leaked canary");
                    }
                }
                if (!leaked) {
                    String restored = restoreAll(vault, "gauntlet/" + fixture.id() + ".txt", redacted);
                    if (!restored.equals(fixture.input())) {
                        failures.add(fixture.id() + " [" + fixture.category() + "] round-trip mismatch");
                    } else {
                        recalled++;
                    }
                }
            } else {
                safeFixtures++;
                String redacted = result.content().orElseThrow();
                if (redacted.equals(fixture.input()) && result.secretCount() == 0) {
                    safePreserved++;
                } else {
                    failures.add(fixture.id() + " [" + fixture.category() + "] false positive: " + redacted);
                }
            }
        }

        assertTrue(secretFixtures >= 300, "too few secret fixtures: " + secretFixtures);
        assertTrue(safeFixtures >= 100, "too few false-positive fixtures: " + safeFixtures);
        double recall = secretFixtures == 0 ? 0.0 : (double) recalled / secretFixtures;
        assertTrue(recall >= MIN_RECALL,
                "recall " + recall + " below " + MIN_RECALL + "; failures=" + failures.subList(0, Math.min(10, failures.size())));
        assertEquals(safeFixtures, safePreserved,
                "false-positive fixtures must pass unchanged; failures=" + failures);
    }

    private static String restoreAll(Vault vault, String path, String redacted) {
        Matcher matcher = Placeholders.matcher(redacted);
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        while (matcher.find()) {
            out.append(redacted, cursor, matcher.start());
            String value = vault.restore(path, matcher.group());
            if (value == null) throw new AssertionError("placeholder did not restore");
            out.append(value);
            cursor = matcher.end();
        }
        out.append(redacted, cursor, redacted.length());
        return out.toString();
    }

    private static List<Fixture> load() throws IOException {
        InputStream stream = RedactionGauntletTest.class.getResourceAsStream("/redaction/gauntlet.tsv");
        if (stream == null) throw new IOException("missing /redaction/gauntlet.tsv");
        List<Fixture> fixtures = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\t", 5);
                if (parts.length != 5) {
                    throw new IOException("bad fixture line " + lineNumber);
                }
                List<String> canaries = parts[3].isEmpty() ? List.of() : List.of(parts[3].split("\\|"));
                fixtures.add(new Fixture(parts[0], parts[1].equals("secret"), parts[2], canaries, unescape(parts[4])));
            }
        }
        return fixtures;
    }

    private static String unescape(String value) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                char next = value.charAt(++i);
                switch (next) {
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case 'r' -> out.append('\r');
                    case '\\' -> out.append('\\');
                    default -> out.append('\\').append(next);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
