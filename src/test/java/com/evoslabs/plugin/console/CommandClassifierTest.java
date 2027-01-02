package com.evoslabs.plugin.console;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CommandClassifierTest {

    @Test
    void fixtureTableSeparatesFalsePositivesFromDangerousCommands() throws IOException {
        InputStream stream = getClass().getResourceAsStream("/console/classification-fixtures.tsv");
        assertNotNull(stream, "classification fixture table is missing");
        String table = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (String rawLine : table.split("\\R")) {
            String line = rawLine;
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\t", -1);
            assertEquals(5, parts.length, "bad fixture row: " + rawLine);
            String id = parts[0];
            int expectedTier = Integer.parseInt(parts[1]);
            boolean expectedSelector = Boolean.parseBoolean(parts[2]);
            String expectedUnwrapped = parts[3];
            String command = parts[4];
            CommandClassifier.Classification result = CommandClassifier.classify(command);
            checked++;
            if (!result.valid()
                    || result.tier() != expectedTier
                    || result.selector() != expectedSelector
                    || !result.unwrapped().equals(expectedUnwrapped)) {
                failures.add(id + " command=[" + command + "] got tier=" + result.tier()
                        + " selector=" + result.selector()
                        + " unwrapped=[" + result.unwrapped() + "]"
                        + " valid=" + result.valid());
            }
        }
        assertTrue(checked >= 60, "expected at least 60 fixtures, got " + checked);
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }

    @Test
    void unwrapsNestedExecuteWrappersAndKeepsWrapperTrace() {
        CommandClassifier.Classification result = CommandClassifier.classify(
                "execute as @p at @s run execute if block ~ ~ ~ stone run op Steve");
        assertTrue(result.valid());
        assertEquals("op Steve", result.unwrapped());
        assertEquals(List.of("execute", "execute"), result.wrappers());
        assertEquals(3, result.tier());
        assertTrue(result.selector());
        assertEquals("destructive", result.category());
    }

    @Test
    void quotedRunTokenIsNotAWrapper() {
        CommandClassifier.Classification result = CommandClassifier.classify(
                "execute as Steve run say \"run op Steve\"");
        assertTrue(result.valid());
        assertEquals("say \"run op Steve\"", result.unwrapped());
        assertEquals(List.of("execute"), result.wrappers());
        assertEquals(1, result.tier());
        assertFalse(result.selector());
    }

    @Test
    void invalidAndBlankInputsAreNotValid() {
        assertFalse(CommandClassifier.classify(null).valid());
        assertFalse(CommandClassifier.classify("   ").valid());
        assertFalse(CommandClassifier.classify("/").valid());
        assertFalse(CommandClassifier.classify("\"\" ").valid());
    }

    @Test
    void messageTextNeverBecomesSelectorOrWrapper() {
        CommandClassifier.Classification say = CommandClassifier.classify("say @a execute run op");
        assertEquals(1, say.tier());
        assertFalse(say.selector());
        assertEquals("say @a execute run op", say.unwrapped());

        CommandClassifier.Classification tell = CommandClassifier.classify("tell Steve @e");
        assertEquals(1, tell.tier());
        assertFalse(tell.selector());
    }
}
