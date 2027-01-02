package com.evoslabs.plugin.console;

import com.evoslabs.plugin.enforce.CircuitBreaker;
import com.evoslabs.plugin.enforce.EnforcementGate;
import com.evoslabs.plugin.testutil.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleCommandServiceTest {

    @TempDir
    Path temp;

    private static final class RecordingExecutor implements ConsoleCommandService.CommandExecutor {
        final List<CommandClassifier.Classification> calls = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<ConsoleCommandService.Execution>> pending =
                new CopyOnWriteArrayList<>();
        boolean completeImmediately = true;
        boolean throwOnExecute;

        @Override
        public java.util.concurrent.CompletionStage<ConsoleCommandService.Execution> execute(
                CommandClassifier.Classification classification) {
            calls.add(classification);
            if (throwOnExecute) throw new IllegalStateException("executor failed");
            if (completeImmediately) {
                return CompletableFuture.completedFuture(ConsoleCommandService.Execution.ok("dispatched"));
            }
            CompletableFuture<ConsoleCommandService.Execution> future = new CompletableFuture<>();
            pending.add(future);
            return future;
        }
    }

    @Test
    void inFlightDuplicateAcksWithoutExecutingTwice() {
        MutableClock clock = new MutableClock(100L);
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        RecordingExecutor executor = new RecordingExecutor();
        executor.completeImmediately = false;
        ConsoleCommandService service = new ConsoleCommandService(
                store, executor, null, clock::millis);
        List<ConsoleCommandService.Outcome> outcomes = new ArrayList<>();

        service.handle(new ConsoleCommandService.CommandRequest("c1", "op Steve", 5L),
                "boot", 5L, outcomes::add);
        assertEquals(1, executor.calls.size());
        assertEquals(0, outcomes.size(), "ack must wait for execution completion");

        service.handle(new ConsoleCommandService.CommandRequest("c1", "op Steve", 5L),
                "boot", 5L, outcomes::add);
        assertEquals(1, executor.calls.size(), "in-flight duplicate executed again");
        assertEquals(1, outcomes.size());
        assertEquals(ConsoleProtocol.STATUS_DUPLICATE, outcomes.get(0).status());

        executor.pending.get(0).complete(ConsoleCommandService.Execution.ok("dispatched"));
        assertEquals(2, outcomes.size());
        assertEquals(ConsoleProtocol.STATUS_OK, outcomes.get(1).status());
        assertEquals(3, outcomes.get(1).tier());
        assertEquals("op Steve", outcomes.get(1).normalizedCommand());

        service.handle(new ConsoleCommandService.CommandRequest("c1", "op Steve", 5L),
                "boot", 5L, outcomes::add);
        assertEquals(1, executor.calls.size());
        assertEquals(ConsoleProtocol.STATUS_DUPLICATE, outcomes.get(2).status());
    }

    @Test
    void duplicateAfterServiceRestartNeverExecutesAgain() {
        MutableClock clock = new MutableClock(100L);
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        RecordingExecutor executor = new RecordingExecutor();
        ConsoleCommandService first = new ConsoleCommandService(store, executor, null, clock::millis);
        List<ConsoleCommandService.Outcome> outcomes = new ArrayList<>();
        first.handle(new ConsoleCommandService.CommandRequest(
                        "persisted-1", "say hello", 2L), "boot-1", 2L, outcomes::add);
        assertEquals(1, executor.calls.size());
        assertEquals(ConsoleProtocol.STATUS_OK, outcomes.get(0).status());

        ConsoleStateStore reopened = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        RecordingExecutor secondExecutor = new RecordingExecutor();
        ConsoleCommandService second = new ConsoleCommandService(
                reopened, secondExecutor, null, clock::millis);
        List<ConsoleCommandService.Outcome> afterRestart = new ArrayList<>();
        second.handle(new ConsoleCommandService.CommandRequest(
                "persisted-1", "say hello", 2L), "boot-2", 2L, afterRestart::add);
        assertEquals(0, secondExecutor.calls.size(), "restart duplicate executed again");
        assertEquals(ConsoleProtocol.STATUS_DUPLICATE, afterRestart.get(0).status());
    }

    @Test
    void staleLeaseIsRejectedBeforeDedupeAndDoesNotPoisonId() {
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        RecordingExecutor executor = new RecordingExecutor();
        ConsoleCommandService service = new ConsoleCommandService(
                store, executor, null, () -> 100L);
        List<ConsoleCommandService.Outcome> outcomes = new ArrayList<>();

        service.handle(new ConsoleCommandService.CommandRequest("c1", "say hello", 4L),
                "boot", 5L, outcomes::add);
        assertEquals(0, executor.calls.size());
        assertEquals(ConsoleProtocol.STATUS_REJECTED_LEASE, outcomes.get(0).status());
        assertNull(store.findProcessed("c1"));

        service.handle(new ConsoleCommandService.CommandRequest("c1", "say hello", 5L),
                "boot", 5L, outcomes::add);
        assertEquals(1, executor.calls.size());
        assertEquals(ConsoleProtocol.STATUS_OK, outcomes.get(1).status());
    }

    @Test
    void wrapperUnwrappingAndSelectorTierAreReportedInOutcome() {
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        RecordingExecutor executor = new RecordingExecutor();
        ConsoleCommandService service = new ConsoleCommandService(
                store, executor, null, () -> 100L);
        List<ConsoleCommandService.Outcome> outcomes = new ArrayList<>();
        service.handle(new ConsoleCommandService.CommandRequest(
                        "wrap-1", "execute as @a run op Steve", 6L),
                "boot", 6L, outcomes::add);
        assertEquals(1, executor.calls.size());
        assertEquals("op Steve", executor.calls.get(0).unwrapped());
        assertEquals(3, outcomes.get(0).tier());
        assertTrue(outcomes.get(0).selector());
        assertTrue(outcomes.get(0).executed());
    }

    @Test
    void executorFailureReportsErrorAndDuplicateDoesNotRetry() {
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        RecordingExecutor executor = new RecordingExecutor();
        executor.throwOnExecute = true;
        ConsoleCommandService service = new ConsoleCommandService(
                store, executor, null, () -> 100L);
        List<ConsoleCommandService.Outcome> outcomes = new ArrayList<>();
        service.handle(new ConsoleCommandService.CommandRequest("err-1", "say hi", 1L),
                "boot", 1L, outcomes::add);
        assertEquals(ConsoleProtocol.STATUS_ERROR, outcomes.get(0).status());
        assertEquals("error", store.findProcessed("err-1").status);

        executor.throwOnExecute = false;
        service.handle(new ConsoleCommandService.CommandRequest("err-1", "say hi", 1L),
                "boot", 1L, outcomes::add);
        assertEquals(1, executor.calls.size());
        assertEquals(ConsoleProtocol.STATUS_DUPLICATE, outcomes.get(1).status());
    }

    @Test
    void enforcementGateDenialIsStoredAndNeverRetried() {
        MutableClock clock = new MutableClock(100L);
        CircuitBreaker breaker = new CircuitBreaker(clock::millis);
        for (int i = 0; i < CircuitBreaker.Category.COMMAND.limit(); i++) {
            assertTrue(breaker.tryAcquire(CircuitBreaker.Category.COMMAND).allowed());
        }
        EnforcementGate gate = new EnforcementGate(null, breaker, null);
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        RecordingExecutor executor = new RecordingExecutor();
        ConsoleCommandService service = new ConsoleCommandService(store, executor, gate, clock::millis);
        List<ConsoleCommandService.Outcome> outcomes = new ArrayList<>();
        service.handle(new ConsoleCommandService.CommandRequest("deny-1", "say hello", 3L),
                "boot", 3L, outcomes::add);
        assertEquals(0, executor.calls.size());
        assertEquals(ConsoleProtocol.STATUS_DENIED, outcomes.get(0).status());
        assertEquals("denied", store.findProcessed("deny-1").status);

        service.handle(new ConsoleCommandService.CommandRequest("deny-1", "say hello", 3L),
                "boot", 3L, outcomes::add);
        assertEquals(0, executor.calls.size());
        assertEquals(ConsoleProtocol.STATUS_DUPLICATE, outcomes.get(1).status());
    }

    @Test
    void missingIdOrLeaseRejectsWithoutTouchingExecutor() {
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        RecordingExecutor executor = new RecordingExecutor();
        ConsoleCommandService service = new ConsoleCommandService(
                store, executor, null, () -> 100L);
        List<ConsoleCommandService.Outcome> outcomes = new ArrayList<>();
        service.handle(new ConsoleCommandService.CommandRequest("", "say hi", 1L),
                "boot", 0L, outcomes::add);
        service.handle(new ConsoleCommandService.CommandRequest("id", "say hi", 1L),
                "boot", 0L, outcomes::add);
        assertEquals(0, executor.calls.size());
        assertEquals(ConsoleProtocol.STATUS_REJECTED, outcomes.get(0).status());
        assertEquals(ConsoleProtocol.STATUS_REJECTED_LEASE, outcomes.get(1).status());
    }
}
