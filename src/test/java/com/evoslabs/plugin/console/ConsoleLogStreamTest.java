package com.evoslabs.plugin.console;

import com.evoslabs.plugin.testutil.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleLogStreamTest {

    @TempDir
    Path temp;

    @Test
    void batchesAtLimitAndFlushesPartialBatchOnTimer() {
        MutableClock clock = new MutableClock(500L);
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        List<List<ConsoleProtocol.ConsoleLine>> batches = new ArrayList<>();
        ConsoleLogStream stream = new ConsoleLogStream(
                logger, store, null, batches::add, clock::millis, 3);
        stream.start();
        logger.info("one");
        logger.info("two");
        assertTrue(batches.isEmpty());
        logger.warning("three");
        assertEquals(1, batches.size());
        assertEquals(3, batches.get(0).size());
        assertEquals("one", batches.get(0).get(0).message);
        assertEquals(500L, batches.get(0).get(0).timestamp);

        logger.info("four");
        assertTrue(batches.size() == 1);
        stream.flush();
        assertEquals(2, batches.size());
        assertEquals(1, batches.get(1).size());
        stream.close();
        stream.flush();
        logger.info("late");
        stream.flush();
        assertEquals(2, batches.size(), "closed stream accepted a late line");
    }

    @Test
    void persistedDropRulesAndInternalLoggerFilterApplyBeforeBuffering() {
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        store.setRules(List.of(new ConsoleProtocol.ConsoleRule(
                "drop-noise", "noise", "drop", true)));
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        List<List<ConsoleProtocol.ConsoleLine>> batches = new ArrayList<>();
        ConsoleLogStream stream = new ConsoleLogStream(
                logger, store, null, batches::add, () -> 1L, 2);
        stream.start();
        logger.info("noise line");
        LogRecord internal = new LogRecord(Level.INFO, "internal");
        internal.setLoggerName("com.evoslabs.plugin.ConsoleSession");
        stream.publish(internal);
        logger.info("safe line");
        stream.flush();
        assertEquals(1, batches.size());
        assertEquals(1, batches.get(0).size());
        assertEquals("safe line", batches.get(0).get(0).message);
        stream.close();
    }
}
