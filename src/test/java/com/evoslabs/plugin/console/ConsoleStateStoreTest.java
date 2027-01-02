package com.evoslabs.plugin.console;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleStateStoreTest {

    @TempDir
    Path temp;

    @Test
    void leaseEpochIsMonotonicAndSurvivesReload() {
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        assertFalse(store.acceptLease(0L));
        assertTrue(store.acceptLease(5L));
        assertTrue(store.acceptLease(5L));
        assertTrue(store.acceptLease(9L));
        assertFalse(store.acceptLease(8L));

        ConsoleStateStore reopened = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        assertEquals(9L, reopened.leaseEpoch());
        assertFalse(reopened.acceptLease(9L - 1L));
        assertTrue(reopened.acceptLease(10L));
    }

    @Test
    void processedCommandIdIsClaimedOnceAndPersistedBeforeDispatch() {
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        assertTrue(store.markStarted("cmd-1", 2, 100L));
        assertFalse(store.markStarted("cmd-1", 2, 101L));
        ConsoleStateStore.ProcessedCommand stored = store.findProcessed("cmd-1");
        assertNotNull(stored);
        assertEquals("started", stored.status);
        assertEquals(2, stored.tier);
        store.complete("cmd-1", "ok", "dispatched", 2, 102L);

        ConsoleStateStore reopened = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        ConsoleStateStore.ProcessedCommand afterRestart = reopened.findProcessed("cmd-1");
        assertNotNull(afterRestart, "processed command ids must persist across restart");
        assertEquals("ok", afterRestart.status);
        assertFalse(reopened.markStarted("cmd-1", 3, 103L),
                "a duplicate after restart must not be re-executed");
    }

    @Test
    void processedCommandTableIsBounded() {
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        for (int i = 0; i < ConsoleStateStore.MAX_PROCESSED_COMMANDS + 5; i++) {
            assertTrue(store.markStarted("cmd-" + i, 1, i));
        }
        assertNull(store.findProcessed("cmd-0"));
        assertNotNull(store.findProcessed("cmd-5"));
        assertNotNull(store.findProcessed("cmd-" + (ConsoleStateStore.MAX_PROCESSED_COMMANDS + 4)));
    }

    @Test
    void rulesPersistAndBadRuleDoesNotDropEverything() {
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        store.setRules(List.of(
                new ConsoleProtocol.ConsoleRule("r1", "secret-token", "drop", true),
                new ConsoleProtocol.ConsoleRule("r2", "[unclosed", "drop", true),
                new ConsoleProtocol.ConsoleRule("r3", "ignore", "keep", true)
        ));
        ConsoleStateStore reopened = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        assertEquals(3, reopened.rules().size());
        assertTrue(reopened.isDropped("INFO", "line with secret-token here", "Server"));
        assertFalse(reopened.isDropped("INFO", "normal line", "Server"));
        assertFalse(reopened.isDropped("INFO", "line with unclosed [ text", "Server"),
                "a malformed persisted rule must not match or drop every line");
    }

    @Test
    void corruptStateFileIsQuarantinedAndStartsClean() throws Exception {
        Files.writeString(temp.resolve("console-state.json"), "{not json");
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        assertEquals(0L, store.leaseEpoch());
        assertTrue(store.acceptLease(3L));
        try (var files = Files.list(temp)) {
            assertTrue(files.anyMatch(path -> path.getFileName().toString()
                    .startsWith("console-state.json.corrupt-")));
        }
    }
}
