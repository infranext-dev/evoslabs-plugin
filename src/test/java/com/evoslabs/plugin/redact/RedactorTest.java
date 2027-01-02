package com.evoslabs.plugin.redact;

import com.evoslabs.plugin.util.Hashing;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedactorTest {
    private static final String PAD = "\n" + "# benign configuration note for the server operator describing standard world settings and diagnostics.\n".repeat(6);

    private static String roundTrip(Vault vault, String path, String redacted) {
        StringBuilder out = new StringBuilder();
        Matcher matcher = Placeholders.matcher(redacted);
        int cursor = 0;
        while (matcher.find()) {
            out.append(redacted, cursor, matcher.start());
            String value = vault.restore(path, matcher.group());
            assertTrue(value != null, "placeholder must restore for " + path);
            out.append(value);
            cursor = matcher.end();
        }
        out.append(redacted, cursor, redacted.length());
        return out.toString();
    }

    @Test
    void redactsKeyNameValuesAndRoundTrips() {
        InMemoryVault vault = new InMemoryVault();
        Redactor redactor = new Redactor(vault);
        String input = "password=hunter2\n"
                + "{\"api_key\": \"abc123secret\", \"user\": \"alice\"}\n"
                + "db_password: \"s3cr3t value\"\n"
                + "GITHUB_TOKEN=ghp_1234567890abcdefghijklmnopqrstuvwxyz\n"
                + "author: Steve\n"
                + "tokenizer-mode: fast\n";
        RedactionResult result = redactor.redact("plugins/Test/config.yml", input);
        String redacted = result.content().orElseThrow();
        assertFalse(redacted.contains("hunter2"));
        assertFalse(redacted.contains("abc123secret"));
        assertFalse(redacted.contains("s3cr3t value"));
        assertFalse(redacted.contains("ghp_1234567890abcdefghijklmnopqrstuvwxyz"));
        assertTrue(redacted.contains("author: Steve"));
        assertTrue(redacted.contains("tokenizer-mode: fast"));
        assertTrue(redacted.contains("\"user\": \"alice\""));
        assertTrue(result.counts().getOrDefault(SecretCategory.KEY_NAME, 0) >= 4);
        assertEquals(input, roundTrip(vault, "plugins/Test/config.yml", redacted));
    }

    @Test
    void redactsKnownFormats() {
        String[] secrets = {
                "ghp_" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8",
                "github_pat_11ABCDEFG_0123456789abcdefghijkl",
                "xoxb-1234567890-1234567890123-abcdefghijklmnop",
                "sk_live_1234567890abcdefghijklmnop",
                "sk-proj-abcdefghijklmnopqrstuvwx1234",
                "AIzaSyA1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q",
                "AKIAIOSFODNN7EXAMPLE",
                "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U",
                "https://discord.com/api/webhooks/123456789012345678/abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOP",
                "https://hooks.slack.com/services/T00000000/B00000000/abcdefghijklmnopqrstuvwx",
        };
        InMemoryVault vault = new InMemoryVault();
        Redactor redactor = new Redactor(vault);
        for (String secret : secrets) {
            String input = "value: " + secret + PAD;
            RedactionResult result = redactor.redact("f.sk", input);
            String redacted = result.content().orElseThrow();
            assertFalse(redacted.contains(secret), "not redacted: " + secret);
            assertEquals(input, roundTrip(vault, "f.sk", redacted));
        }
        RedactionResult bearer = redactor.redact("f.sk", "use Bearer abcdef0123456789xyz now" + PAD);
        assertFalse(bearer.content().orElseThrow().contains("abcdef0123456789xyz"));

        String pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEpAIBAAKCAQEA1234567890abcdef\n-----END RSA PRIVATE KEY-----" + PAD;
        RedactionResult pemResult = redactor.redact("f.sk", pem);
        assertFalse(pemResult.content().orElseThrow().contains("MIIEpAIBAAKCAQEA"));
        assertEquals(pem, roundTrip(vault, "f.sk", pemResult.content().orElseThrow()));
    }

    @Test
    void redactsJdbcWebhookRconAndPlayerIps() {
        InMemoryVault vault = new InMemoryVault();
        Redactor redactor = new Redactor(vault);
        String input = "jdbc:mysql://db:3306/app?user=app&password=dbpass123\n"
                + "mongodb://app:mongopass@mongo:27017/app\n"
                + "https://hooks.example.com/webhook/hooksecret99\n"
                + "rcon_password=rconsecret77\n"
                + "player joined from 203.0.113.45:25565\n"
                + "peer=2001:db8::1 and fe80::a1b2:c3d4\n" + PAD;
        RedactionResult result = redactor.redact("server.properties", input);
        String redacted = result.content().orElseThrow();
        for (String secret : new String[]{
                "dbpass123", "mongopass", "hooksecret99", "rconsecret77",
                "203.0.113.45", "2001:db8::1", "fe80::a1b2:c3d4"}) {
            assertFalse(redacted.contains(secret), "not redacted: " + secret);
        }
        assertEquals(input, roundTrip(vault, "server.properties", redacted));
        assertTrue(result.counts().getOrDefault(SecretCategory.IP, 0) >= 3);
        assertTrue(result.counts().getOrDefault(SecretCategory.JDBC_WEBHOOK_RCON, 0) >= 2);
    }

    @Test
    void entropyLayerRedactsRandomHexButNotUuidsVersionsOrRepeatedHex() {
        InMemoryVault vault = new InMemoryVault();
        Redactor redactor = new Redactor(vault);
        String random = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";
        RedactionResult result = redactor.redact("x.dat", "material=" + random + PAD);
        assertFalse(result.content().orElseThrow().contains(random));
        assertTrue(result.counts().containsKey(SecretCategory.ENTROPY));

        String safe = "uuid=550e8400-e29b-41d4-a716-446655440000 version=1.21.11 time=12:30:45 "
                + "repeated=deadbeefdeadbeefdeadbeefdeadbeef color=#aabbcc short=deadbeef";
        RedactionResult safeResult = redactor.redact("safe.yml", safe);
        assertEquals(safe, safeResult.content().orElseThrow());
        assertEquals(0, safeResult.secretCount());
        assertTrue(Redactor.isHighEntropyHex(random));
        assertFalse(Redactor.isHighEntropyHex("deadbeefdeadbeefdeadbeefdeadbeef"));
        assertFalse(Redactor.isHighEntropyHex("00000000000000000000000000000000"));
        assertFalse(Redactor.isHighEntropyHex("short"));
    }

    @Test
    void everyOccurrenceGetsAFreshUuidPlaceholderWithNoSecretHash() {
        InMemoryVault vault = new InMemoryVault();
        Redactor redactor = new Redactor(vault);
        String secret = "hunter2-secret-value";
        String input = "password=" + secret + "\npassword=" + secret + PAD;
        RedactionResult result = redactor.redact("dup.yml", input);
        List<String> placeholders = result.placeholders();
        assertEquals(2, placeholders.size());
        assertFalse(placeholders.get(0).equals(placeholders.get(1)));
        String hash = Hashing.sha256(secret);
        for (String placeholder : placeholders) {
            assertTrue(Placeholders.isToken(placeholder));
            assertFalse(placeholder.contains(hash.substring(0, 8)));
            assertFalse(placeholder.contains(hash.substring(0, 16)));
            assertFalse(placeholder.contains(secret));
            assertEquals(secret, vault.restore("dup.yml", placeholder));
        }
        String redacted = result.content().orElseThrow();
        assertTrue(redacted.contains(placeholders.get(0)));
        assertTrue(redacted.contains(placeholders.get(1)));
        assertEquals(input, roundTrip(vault, "dup.yml", redacted));
    }

    @Test
    void filesOverFortyPercentSecretsAreMetadataOnly() {
        InMemoryVault vault = new InMemoryVault();
        Redactor redactor = new Redactor(vault);
        StringBuilder input = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            input.append("password=supersecretvalue").append(i).append("\n");
        }
        RedactionResult result = redactor.redact("vault.yml", input.toString());
        assertTrue(result.secretRatio() > 0.40, "ratio=" + result.secretRatio());
        assertTrue(result.metadataOnly());
        assertTrue(result.content().isEmpty());
        assertTrue(result.placeholders().isEmpty());
        assertEquals("vault.yml", result.metadata().get("path"));
        assertFalse(result.metadata().toString().contains("supersecret"));
        assertTrue(vault.expected("vault.yml").isEmpty());

        String small = "note: hello\npassword=x\n";
        RedactionResult smallResult = redactor.redact("small.yml", small);
        assertFalse(smallResult.metadataOnly());
        assertTrue(smallResult.content().isPresent());
        assertTrue(Map.of("metadataOnly", false).containsKey("metadataOnly"));
    }
}
