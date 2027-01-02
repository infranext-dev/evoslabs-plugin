package com.evoslabs.plugin.redact;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WriteValidatorTest {

    @Test
    void validatesAndRestoresKnownPlaceholdersAndSupportsPatches() {
        InMemoryVault vault = new InMemoryVault();
        Redactor redactor = new Redactor(vault);
        WriteValidator validator = new WriteValidator(vault);
        PatchEditor editor = new PatchEditor(vault);

        String original = "password=oldpass123\nmotd=hello\n";
        RedactionResult result = redactor.redact("plugins/Test/config.yml", original);
        String redacted = result.content().orElseThrow();
        String placeholder = result.placeholders().get(0);

        String edited = redacted.replace("motd=hello", "motd=world");
        WriteValidator.Result ok = validator.validate("plugins/Test/config.yml", edited);
        assertTrue(ok.valid(), ok.reason());
        assertEquals("password=oldpass123\nmotd=world\n", ok.restoredContent());

        WriteValidator.Result patched = editor.applyPatches(
                "plugins/Test/config.yml", redacted, List.of(new PatchEditor.Patch("motd=hello", "motd=patched")));
        assertTrue(patched.valid(), patched.reason());
        assertEquals("password=oldpass123\nmotd=patched\n", patched.restoredContent());

        WriteValidator.Result preferred = editor.writeWithPreferredPatch(
                "plugins/Test/config.yml", redacted, "completely different", List.of(
                        new PatchEditor.Patch("motd=hello", "motd=preferred")));
        assertTrue(preferred.valid());
        assertEquals("password=oldpass123\nmotd=preferred\n", preferred.restoredContent());

        WriteValidator.Result conflict = editor.applyPatches(
                "plugins/Test/config.yml", redacted, List.of(new PatchEditor.Patch("missing", "x")));
        assertFalse(conflict.valid());
        assertEquals("PATCH_CONFLICT", conflict.code());

        assertTrue(validator.validate("plugins/Test/config.yml", redacted.replace(placeholder, "")).valid(),
                "removing an occurrence stays within the expected multiset");
    }

    @Test
    void rejectsUnknownMovedDuplicatedAndCrossFilePlaceholders() {
        InMemoryVault vault = new InMemoryVault();
        Redactor redactor = new Redactor(vault);
        WriteValidator validator = new WriteValidator(vault);

        String pad = "\n# benign configuration note for the server operator describing standard world settings and diagnostics.\n".repeat(6);
        RedactionResult first = redactor.redact("a.yml", "password=alpha-secret\nuser=alice\n" + pad);
        RedactionResult second = redactor.redact("b.yml", "password=beta-secret\n" + pad);
        String placeholderA = first.placeholders().get(0);
        String placeholderB = second.placeholders().get(0);
        String redactedA = first.content().orElseThrow();

        assertTrue(validator.validate("a.yml", redactedA).valid());

        WriteValidator.Result unknown = validator.validate("a.yml", "x=" + Placeholders.generate());
        assertFalse(unknown.valid());
        assertEquals("UNKNOWN_PLACEHOLDER", unknown.code());

        WriteValidator.Result malformed = validator.validate("a.yml", "__EVOS_SECRET_not-a-uuid__");
        assertFalse(malformed.valid());
        assertEquals("UNKNOWN_PLACEHOLDER", malformed.code());

        WriteValidator.Result crossFile = validator.validate("a.yml", redactedA + "\n" + placeholderB);
        assertFalse(crossFile.valid());
        assertEquals("CROSS_FILE_PLACEHOLDER", crossFile.code());

        WriteValidator.Result duplicated = validator.validate("a.yml", redactedA + "\n" + placeholderA);
        assertFalse(duplicated.valid());
        assertEquals("MOVED_PLACEHOLDER", duplicated.code());
    }
}
