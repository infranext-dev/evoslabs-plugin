package com.evoslabs.plugin.log;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleCaptureTest {

    private Logger logger;

    @BeforeEach
    void setUp() {
        logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
    }

    @AfterEach
    void tearDown() {
        for (Handler handler : logger.getHandlers()) logger.removeHandler(handler);
    }

    @Test
    void closeIsIdempotentAndFinal() {
        ConsoleCapture capture = new ConsoleCapture(logger);
        capture.start();
        capture.close();
        capture.close();
        capture.publish(new LogRecord(Level.SEVERE, "late"));
        assertTrue(capture.lines().isEmpty());
    }

    @Test
    void concurrentPublishNeverExceedsFourHundredLines() {
        ConsoleCapture capture = new ConsoleCapture(logger);
        IntStream.range(0, 1_000).parallel().forEach(i ->
            capture.publish(new LogRecord(Level.SEVERE, "line-" + i)));
        assertEquals(400, capture.lines().size());
    }

    @Test
    void concurrentSizeCheckAndAddIsAtomic() throws Exception {
        ConsoleCapture capture = new ConsoleCapture(logger);
        for (int i = 0; i < 399; i++) {
            capture.publish(new LogRecord(Level.SEVERE, "existing-" + i));
        }

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> publishes = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                publishes.add(workers.submit(() ->
                        capture.publish(new BlockingLogRecord(ready, release))));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            release.countDown();
            for (Future<?> publish : publishes) publish.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }

        assertEquals(400, capture.lines().size());
    }

    @Test
    void startAndStopAreIdempotent() {
        ConsoleCapture capture = new ConsoleCapture(logger);

        capture.start();
        capture.start();
        assertEquals(1, handlerCount(capture));

        capture.stop();
        capture.stop();
        assertEquals(0, handlerCount(capture));
    }

    @Test
    void stopPreservesBufferedLines() {
        ConsoleCapture capture = new ConsoleCapture(logger);
        capture.start();
        capture.publish(new LogRecord(Level.SEVERE, "before-stop"));

        capture.stop();

        assertEquals(1, capture.lines().size());
        assertEquals("before-stop", capture.lines().get(0).message());
    }

    @Test
    void directPublishIsAllowedBeforeStartAndAfterStop() {
        ConsoleCapture capture = new ConsoleCapture(logger);
        capture.publish(new LogRecord(Level.SEVERE, "before-start"));
        capture.start();
        capture.stop();
        capture.publish(new LogRecord(Level.SEVERE, "after-stop"));

        assertEquals(2, capture.lines().size());
    }

    @Test
    void startAfterCloseCannotReopen() {
        ConsoleCapture capture = new ConsoleCapture(logger);
        capture.start();
        capture.close();

        capture.start();
        capture.publish(new LogRecord(Level.SEVERE, "late"));

        assertEquals(0, handlerCount(capture));
        assertTrue(capture.lines().isEmpty());
    }

    private static final class BlockingLogRecord extends LogRecord {
        private final CountDownLatch ready;
        private final CountDownLatch release;

        private BlockingLogRecord(CountDownLatch ready, CountDownLatch release) {
            super(Level.SEVERE, "blocked");
            this.ready = ready;
            this.release = release;
        }

        @Override
        public String getMessage() {
            ready.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("timed out waiting to publish");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError(exception);
            }
            return super.getMessage();
        }
    }

    private int handlerCount(ConsoleCapture capture) {
        int count = 0;
        for (Handler handler : logger.getHandlers()) {
            if (handler == capture) count++;
        }
        return count;
    }
}
