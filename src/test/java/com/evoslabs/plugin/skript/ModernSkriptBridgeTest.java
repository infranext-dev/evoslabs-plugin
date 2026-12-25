package com.evoslabs.plugin.skript;

import ch.njol.skript.ScriptLoader.ScriptInfo;
import ch.njol.skript.config.Config;
import ch.njol.skript.config.Node;
import ch.njol.skript.config.SimpleNode;
import ch.njol.skript.log.LogEntry;
import ch.njol.skript.log.LogHandler;
import ch.njol.skript.log.HandlerList;
import ch.njol.skript.lang.parser.ParserInstance;
import ch.njol.util.OpenCloseable;
import com.evoslabs.plugin.skript.SkriptBridge.Diagnostic;
import com.evoslabs.plugin.skript.ModernSkriptBridge.RetentionEscalationState;
import com.evoslabs.plugin.skript.SkriptBridge.ReloadHandle;
import com.evoslabs.plugin.skript.SkriptBridge.ReloadReport;
import com.evoslabs.plugin.skript.SkriptBridge.ReloadRequest;
import com.evoslabs.plugin.sync.SyncJobRunner;
import com.evoslabs.plugin.testutil.FakeScheduler;
import com.evoslabs.plugin.util.PluginScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.skriptlang.skript.lang.script.Script;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModernSkriptBridgeTest {

    private static final String SCRIPT = "scripts/hello.sk";
    private static final String ALREADY_LOADED = "scripts/already.sk";

    @TempDir
    Path temp;

    private FakeScheduler scheduler;
    private FakeAccess access;
    private ModernSkriptBridge bridge;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(temp.resolve("scripts"));
        Files.writeString(temp.resolve(SCRIPT), "key: value\n");
        scheduler = new FakeScheduler();
        access = new FakeAccess(scheduler);
        bridge = new ModernSkriptBridge(null, temp, scheduler, access);
    }

    @Test
    void asyncReloadReturnsWithoutBlockingAndWorkerCompletionOnlySchedulesMainWork() {
        ReloadHandle handle = bridge.reload(request(500));
        boolean completedBeforeLoad = handle.completion().isDone();

        int getLogBeforeWorker = access.capture.getLogCalls;
        int stopBeforeWorker = access.capture.stopCalls;
        int logAllBeforeWorker = access.logAllCalls;
        completeLoadOnWorker();

        assertAll(
                () -> assertFalse(completedBeforeLoad, "reload completed while the fake loader was alive"),
                () -> assertFalse(handle.completion().isDone()),
                () -> assertEquals(0, access.loadFuture.getCalls, "plugin called a blocking future.get"),
                () -> assertEquals(getLogBeforeWorker, access.capture.getLogCalls),
                () -> assertEquals(stopBeforeWorker, access.capture.stopCalls),
                () -> assertEquals(logAllBeforeWorker, access.logAllCalls),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );

        scheduler.runMainTasks();
        assertFalse(handle.completion().isDone(), "verification ran before its delay");
        scheduler.advanceTime(499);
        scheduler.runDueTasks();
        assertFalse(handle.completion().isDone());
        scheduler.advanceTime(1);
        scheduler.runMainTasks();

        ReloadReport report = handle.completion().getNow(null);
        assertAll(
                () -> assertNotNull(report),
                () -> assertTrue(report.reloaded()),
                () -> assertFalse(report.structured()),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void managedRetentionIsPassedAsOpenCloseableAndNeverMainStopped() {
        // B5 production-managed proof: the real capture is handed to Skript and opened /
        // closed on the supplier thread with real same-thread ParserInstance registration.
        access.useManagedCapture = true;

        ReloadHandle handle = bridge.reload(request(500));

        assertSame(access.managedCapture, access.lastCloseable,
                "reload must pass the real ManagedLogCapture to loadScripts");
        assertEquals(0, access.managedStopCalls(),
                "main must never stop the real managed capture");

        runOffMain(() -> {
            access.managedCapture.open();
            access.managedCapture.close();
            access.loadFuture.complete(new ScriptInfo());
        });
        scheduler.runMainTasks();
        scheduler.advanceTime(500);
        scheduler.runDueTasks();
        scheduler.runMainTasks();

        assertAll(
                () -> assertTrue(handle.completion().isDone(), "managed load did not complete"),
                () -> assertEquals(1, access.managedHandler.openCalls, "balanced open"),
                () -> assertEquals(1, access.managedHandler.closeCalls, "balanced close"),
                () -> assertEquals(0, access.managedStopCalls(),
                        "main must never stop the real managed capture"),
                () -> assertTrue(access.managedHandler.getLogCalls >= 1,
                        "main reads getLog() after confirmed quiescence"),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        access.managedCapture.retentionStatus().state()),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void synchronizedHandlerConcurrentLoggingDoesNotCorruptState() throws Exception {
        // B5: one locked, immutable-snapshot handler is safe even at loader size > 1 —
        // concurrent log() from many threads must not lose/corrupt entries (a shared
        // UNsynchronized RetainingLogHandler uses a non-thread-safe LinkedList).
        ModernSkriptBridge.ConcurrentRetainingLogHandler handler =
                new ModernSkriptBridge.ConcurrentRetainingLogHandler();
        Node node = node(config(temp.resolve(SCRIPT)), 6);
        int threads = 8;
        int perThread = 250;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread worker = new Thread(() -> {
                ready.countDown();
                awaitLatch(go);
                for (int i = 0; i < perThread; i++) {
                    handler.log(new LogEntry(Level.SEVERE, "e" + i, node));
                }
            }, "modern-bridge-concurrent-loader-" + t);
            workers.add(worker);
            worker.start();
        }
        awaitLatch(ready);
        go.countDown();
        for (Thread worker : workers) joinWorker(worker);

        assertEquals(threads * perThread, handler.getLog().size(),
                "concurrent log() must not lose or corrupt retained entries");
        assertEquals(threads * perThread, handler.getNumErrors());
        // getLog() returns an independent copy each call (not a live shared view).
        Collection<LogEntry> first = handler.getLog();
        Collection<LogEntry> second = handler.getLog();
        assertTrue(first != second, "getLog() must return a copy, not a live view");
        assertEquals(first.size(), second.size());
        first.clear();
        assertEquals(threads * perThread, second.size(),
                "mutating one returned collection must not alter another copy");
        assertEquals(threads * perThread, handler.getLog().size(),
                "mutating a returned collection must not alter retained state");
    }

    @Test
    void managedRetentionLogAllExactlyOnceAndNoDualCapture() throws Exception {
        // B5: real retention is logged on the loader thread, closed before future
        // completion, then printed exactly once from main after confirmed quiescence.
        access.useManagedCapture = true;
        Node node = node(config(temp.resolve(SCRIPT)), 6);

        ReloadHandle handle = bridge.reload(request(100));
        assertEquals(1, access.startCalls, "exactly one retention capture created");
        assertSame(access.managedCapture, access.lastCloseable);
        assertEquals(0, access.managedHandler.getLogCalls,
                "main must not read getLog() before completion");

        runOffMain(() -> {
            access.managedCapture.open();
            access.managedHandler.log(new LogEntry(Level.SEVERE, "bad syntax", node));
            access.managedCapture.close();
            access.loadFuture.complete(new ScriptInfo());
        });
        scheduler.runMainTasks();
        scheduler.advanceTime(100);
        scheduler.runDueTasks();
        scheduler.runMainTasks();

        ReloadReport report = handle.completion().getNow(null);
        assertAll(
                () -> assertNotNull(report),
                () -> assertEquals(1, access.startCalls, "no dual capture"),
                () -> assertEquals(1, access.logAllCalls, "logAll prints exactly once"),
                () -> assertEquals(1, access.loggedEntries.size(),
                        "each retained diagnostic printed exactly once"),
                () -> assertEquals(0, access.managedStopCalls(),
                        "main never stops managed retention"),
                () -> assertTrue(access.managedHandler.getLogCalls >= 1,
                        "main reads getLog() after confirmed quiescence"),
                () -> assertTrue(report.diagnostics().stream().anyMatch(diagnostic ->
                        SCRIPT.equals(diagnostic.path())
                                && Integer.valueOf(6).equals(diagnostic.line())
                                && "error".equals(diagnostic.severity())
                                && "bad syntax".equals(diagnostic.message())),
                        "diagnostic fields must come from the publication-time snapshot")
        );
    }

    @Test
    void managedRetentionSyncModeAlsoNeverMainStops() {
        // B5 mode 0/1 equivalence: sync supplier callbacks still use the real managed
        // capture and real main-thread ParserInstance registration; main never stops it.
        access.async = false;
        access.useManagedCapture = true;

        ReloadHandle handle = bridge.reload(request(100));
        assertSame(access.managedCapture, access.lastCloseable);

        access.managedCapture.open();
        access.managedCapture.close();
        access.loadFuture.complete(new ScriptInfo());
        scheduler.runMainTasks();
        scheduler.advanceTime(100);
        scheduler.runDueTasks();
        scheduler.runMainTasks();

        assertAll(
                () -> assertTrue(handle.completion().isDone()),
                () -> assertEquals(0, access.managedStopCalls(),
                        "main never stops managed retention in sync mode either"),
                () -> assertEquals(1, access.managedHandler.openCalls),
                () -> assertEquals(1, access.managedHandler.closeCalls),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        access.managedCapture.retentionStatus().state())
        );
    }

    @Test
    void b5RedManagedCloseFailureMustNotReadLogOrCompleteNormally() {
        // Formerly behavioral RED on B4, now driving the exact real ManagedLogCapture.
        // The handler always throws before deregistration, so registration remains
        // CONFIRMED_REGISTERED after one bounded retry. No terminal drain is permitted.
        AlwaysFailCloseHandler handler = new AlwaysFailCloseHandler();
        access.useExactManagedCapture(handler);
        List<String> escalations = new CopyOnWriteArrayList<>();
        java.util.logging.Logger logger =
                java.util.logging.Logger.getLogger(ModernSkriptBridge.class.getName());
        java.util.logging.Handler logHandler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                escalations.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(logHandler);
        try {
            ReloadHandle handle = bridge.reload(request(100));
            assertSame(access.managedCapture, access.lastCloseable);
            int loadedScriptsBeforeCompletion = access.loadedScriptsCalls;
            AtomicInteger remainingRegistrations = new AtomicInteger(-1);
            AtomicReference<Throwable> closeFailure = new AtomicReference<>();

            runOffMain(() -> {
                try {
                    access.managedCapture.open();
                    try {
                        access.managedCapture.close();
                    } catch (Throwable throwable) {
                        closeFailure.set(throwable);
                    }
                    // Inspect only on the owning worker thread, before test cleanup.
                    remainingRegistrations.set(identityCountOnCurrentThread(handler));
                    Throwable failure = closeFailure.get();
                    access.loadFuture.completeExceptionally(failure != null
                            ? failure
                            : new AssertionError("managed close unexpectedly succeeded"));
                } finally {
                    // Test-only ThreadLocal cleanup on the owning worker. This deliberately
                    // bypasses the capture so its published BLOCKED state remains observable.
                    handler.stop();
                }
            });
            scheduler.runMainTasks();
            scheduler.advanceTime(100);
            scheduler.runDueTasks();
            for (int slice = 0; slice < 4; slice++) {
                scheduler.advanceTime(10);
                scheduler.runDueTasks();
            }
            scheduler.runMainTasks();

            assertAll(
                    () -> assertNotNull(closeFailure.get(),
                            "genuine pre-deregistration close failure must reach Skript"),
                    () -> assertEquals(1, remainingRegistrations.get(),
                            "failed close must leave the real registration present"),
                    () -> assertEquals(2, handler.closeCalls,
                            "only one bounded same-thread close retry is permitted"),
                    () -> assertEquals(0, handler.getLogCalls,
                            "B5: main must not read getLog() while managed close is unconfirmed"),
                    () -> assertEquals(0, access.logAllCalls,
                            "B5: main must not logAll() while managed close is unconfirmed"),
                    () -> assertEquals(0, access.isAsyncCalls,
                            "B5: no report isAsync access while unconfirmed"),
                    () -> assertEquals(loadedScriptsBeforeCompletion, access.loadedScriptsCalls,
                            "B5: no loadedAfter report access while unconfirmed"),
                    () -> assertFalse(handle.completion().isDone(),
                            "B5: neither normal nor exceptional terminal drain is permitted"),
                    () -> assertFalse(access.managedCapture.retentionStatus().quiescent()),
                    () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_REGISTERED,
                            access.managedCapture.retentionStatus().state()),
                    () -> assertTrue(escalations.stream().anyMatch(message ->
                            message.contains("BLOCKED/UNKNOWN")),
                            "unconfirmed retention must be observably escalated after bounded retries")
            );
        } finally {
            logger.removeHandler(logHandler);
        }
    }

    @Test
    void b5RedRetentionHandlerMustNotInheritRetainingLogHandler() {
        // Formerly behavioral RED on B4. The replacement must directly extend LogHandler
        // and expose none of RetainingLogHandler's stateful deque/print/backup API.
        ModernSkriptBridge.ConcurrentRetainingLogHandler handler =
                new ModernSkriptBridge.ConcurrentRetainingLogHandler();
        assertAll(
                () -> assertEquals(LogHandler.class, handler.getClass().getSuperclass(),
                        "purpose-built retention must directly extend LogHandler"),
                () -> assertFalse(ch.njol.skript.log.RetainingLogHandler.class.isInstance(handler),
                        "B5: retention handler must not inherit RetainingLogHandler stateful API"),
                () -> assertSame(LogHandler.LogResult.CACHED,
                        handler.log(new LogEntry(Level.INFO, "info")),
                        "purpose-built retention must cache every published entry")
        );
    }

    @Test
    void b5RedOutOfOrderManagedClosePreservesUnrelatedHandlers() throws Exception {
        // Formerly behavioral RED: removeHandler pops intervening handlers. A managed close
        // whose head is unrelated must be refused before delegation, leaving both the
        // unrelated head and the managed registration untouched.
        Object capture = newRealManagedCapture();
        LogHandler managed = realHandler(capture);
        OpenCloseable closeable = (OpenCloseable) capture;
        LogHandler unrelated = new LogHandler() {
            @Override
            public LogResult log(LogEntry entry) {
                return LogResult.CACHED;
            }
        };
        try {
            closeable.open();
            unrelated.open();
            Throwable failure = closeFailure(closeable);

            assertAll(
                    () -> assertNotNull(failure,
                            "out-of-order managed close must fail closed before delegation"),
                    () -> assertEquals(List.of(unrelated, managed), handlersOnCurrentThread(),
                            "refused close must preserve the unrelated head and managed registration"),
                    () -> assertFalse(((ModernSkriptBridge.ManagedLogCapture) capture)
                            .retentionStatus().quiescent(),
                            "out-of-order close must remain fail-closed"),
                    () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_REGISTERED,
                            ((ModernSkriptBridge.ManagedLogCapture) capture)
                                    .retentionStatus().state())
            );
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void b5RedWrongThreadManagedCloseIsRefused() throws Exception {
        // Formerly behavioral RED: main has no matching open and must not delegate close or
        // inspect the worker's ThreadLocal. The worker independently proves its own
        // registration remains present after the refused main-thread close.
        Object capture = newRealManagedCapture();
        LogHandler managed = realHandler(capture);
        OpenCloseable closeable = (OpenCloseable) capture;
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch inspect = new CountDownLatch(1);
        AtomicInteger workerRegistrations = new AtomicInteger(-1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                closeable.open();
                opened.countDown();
                awaitLatch(inspect);
                workerRegistrations.set(identityCountOnCurrentThread(managed));
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
                opened.countDown();
            } finally {
                clearCurrentThreadHandlers();
            }
        }, "modern-bridge-wrong-thread-close-owner");
        worker.start();
        awaitLatch(opened);
        Throwable failure;
        try {
            failure = closeFailure(closeable);
        } finally {
            inspect.countDown();
            joinWorker(worker);
        }

        assertAll(
                () -> assertNotNull(failure,
                        "wrong-thread close without a matching open must be refused"),
                () -> assertEquals(1, workerRegistrations.get(),
                        "wrong-thread close must leave the owner's registration untouched"),
                () -> assertNull(workerFailure.get(),
                        () -> "worker failed: " + workerFailure.get()),
                () -> assertFalse(((ModernSkriptBridge.ManagedLogCapture) capture)
                        .retentionStatus().quiescent(),
                        "wrong-thread close must leave managed completion fail-closed"),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_REGISTERED,
                        ((ModernSkriptBridge.ManagedLogCapture) capture)
                                .retentionStatus().state())
        );
    }

    @Test
    void b5RedDuplicateManagedCloseIsProtocolFailure() throws Exception {
        // Formerly behavioral RED: a second close has no matching open generation and
        // must not be treated as a successful decrement.
        Object capture = newRealManagedCapture();
        LogHandler managed = realHandler(capture);
        OpenCloseable closeable = (OpenCloseable) capture;
        try {
            closeable.open();
            closeable.close();
            Throwable failure = closeFailure(closeable);

            assertAll(
                    () -> assertNotNull(failure, "duplicate managed close must be refused"),
                    () -> assertEquals(0, identityCountOnCurrentThread(managed),
                            "balanced close must leave no managed registration")
            );
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void watchdogWorkerLossEscalatesExactlyThreeRetriesAndOneLog() {
        access.useExactManagedCapture(new TrackingHandler());
        try (EscalationLog log = new EscalationLog()) {
            ReloadHandle handle = bridge.reload(request(5_000));
            runOffMain(() -> access.managedCapture.open());

            scheduler.advanceTime(ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS);
            scheduler.runDueTasks();
            pumpMainSlices(3);

            assertAll(
                    () -> assertEquals(1, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(3, observation(handle).retryCallbacks()),
                    () -> assertEquals(3, observation(handle).retentionRetries()),
                    () -> assertEquals(RetentionEscalationState.ESCALATED,
                            observation(handle).state()),
                    () -> assertEquals(1, observation(handle).escalationLogs()),
                    () -> assertEquals(1, log.blockedCount()),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertFalse(handle.completion().isDone())
            );

            handle.cancel();
            handle.cancel();
            pumpMainSlices(2);
            assertEquals(1, log.blockedCount(),
                    "repeated main close must not escalate or drain twice");
            assertFalse(handle.completion().isDone());
        }
    }

    @Test
    void watchdogQueueThenThrowLeavesAcceptedCallbackQueued() {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        TrackingHandler handler = new TrackingHandler();
        access.useExactManagedCapture(handler);
        try (EscalationLog log = new EscalationLog()) {
            access.loadScriptsHook = () -> access.managedCapture.open();
            queueing.armLater();
            ReloadHandle handle = bridge.reload(request(5_000));
            AtomicInteger completions = new AtomicInteger();
            handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());

            assertEquals(1, queueing.laterRejections);
            assertEquals(0, observation(handle).watchdogCallbacks());
            assertEquals(0, observation(handle).retentionRetries());
            scheduler.advanceTime(ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS);
            scheduler.runDueTasks();
            pumpMainSlices(3);

            assertAll(
                    () -> assertEquals(0, observation(handle).terminationCallbacks()),
                    () -> assertEquals(0, observation(handle).verificationCallbacks()),
                    () -> assertEquals(0, observation(handle).finishCallbacks()),
                    () -> assertEquals(1, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(3, observation(handle).retryCallbacks()),
                    () -> assertEquals(3, observation(handle).retentionRetries()),
                    () -> assertEquals(RetentionEscalationState.ESCALATED,
                            observation(handle).state()),
                    () -> assertEquals(1, observation(handle).escalationLogs()),
                    () -> assertEquals(1, log.blockedCount()),
                    () -> assertEquals(0, queueing.mainRejections),
                    () -> assertEquals(1, queueing.laterRejections),
                    () -> assertFalse(observation(handle).rejectionRecorded()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, completions.get()),
                    () -> assertFalse(handle.completion().isDone())
            );
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void watchdogNotSubmittedRejectionUsesBoundedMainInlineEscalation() {
        RejectingScheduler rejecting = useRejectingScheduler(true);
        access.useExactManagedCapture(new TrackingHandler());
        try (EscalationLog log = new EscalationLog()) {
            // Open when the real capture is created so the required pre-delegation
            // watchdog observes active retention even when every submission rejects.
            access.startRetainingLogHook = () -> access.managedCapture.open();
            ReloadHandle handle = bridge.reload(request(5_000));

            assertAll(
                    () -> assertEquals(1, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(3, observation(handle).retryCallbacks()),
                    () -> assertEquals(3, observation(handle).retentionRetries()),
                    () -> assertEquals(RetentionEscalationState.ESCALATED,
                            observation(handle).state()),
                    () -> assertEquals(1, observation(handle).escalationLogs()),
                    () -> assertEquals(1, log.blockedCount()),
                    () -> assertEquals(4, rejecting.rejections.get()),
                    () -> assertFalse(handle.completion().isDone())
            );
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void watchdogLaterQuiescenceRecoversAndRepeatedCloseCompletesOnce() throws Exception {
        access.useExactManagedCapture(new TrackingHandler());
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        try (EscalationLog log = new EscalationLog()) {
            ReloadHandle handle = bridge.reload(request(100));
            Thread worker = new Thread(() -> {
                try {
                    access.managedCapture.open();
                    opened.countDown();
                    awaitLatch(release);
                    access.managedCapture.close();
                    access.loadFuture.complete(new ScriptInfo());
                } catch (Throwable throwable) {
                    workerFailure.set(throwable);
                    opened.countDown();
                }
            }, "modern-bridge-watchdog-recovery-worker");
            worker.start();
            try {
                awaitLatch(opened);
                scheduler.advanceTime(ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS);
                scheduler.runDueTasks();
                pumpMainSlices(3);

                assertEquals(RetentionEscalationState.ESCALATED, observation(handle).state());
                assertEquals(1, log.blockedCount());
                assertFalse(handle.completion().isDone());

                scheduler.setMainThread(false);
                release.countDown();
                joinWorker(worker);
                scheduler.setMainThread(true);
                if (workerFailure.get() != null) throw new AssertionError(workerFailure.get());
                runMainVerification(100);
                handle.cancel();
                handle.cancel();
                pumpMainSlices(2);

                assertAll(
                        () -> assertTrue(handle.completion().isDone()),
                        () -> assertFalse(handle.completion().isCompletedExceptionally()),
                        () -> assertEquals(RetentionEscalationState.RECOVERED,
                                observation(handle).state()),
                        () -> assertEquals(1, observation(handle).escalationLogs()),
                        () -> assertEquals(1, log.blockedCount()),
                        () -> assertEquals(1, access.logAllCalls)
                );
            } finally {
                release.countDown();
                scheduler.setMainThread(true);
                joinWorker(worker);
                clearCurrentThreadHandlers();
            }
        }
    }

    @Test
    void queueThenThrowTerminationLeavesAcceptedCallbackQueued() {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        ReloadHandle handle = bridge.reload(request(5_000));
        handle.cancel();
        queueing.armMain();
        completeLoadOnWorker();

        boolean completedBeforeAcceptedCallback = handle.completion().isDone();
        scheduler.runMainTasks();

        assertAll(
                () -> assertFalse(completedBeforeAcceptedCallback,
                        "submitted termination must not invoke the off-main rejection fallback"),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, queueing.mainRejections),
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertFalse(observation(handle).rejectionRecorded())
        );
    }

    @Test
    void queueThenThrowVerificationRunsAcceptedCallbackExactlyOnce() {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        ReloadHandle handle = bridge.reload(request(100));
        completeLoadOnWorker();
        queueing.armLater();
        scheduler.runMainTasks();

        int callbacksBeforeAccepted = observation(handle).verificationCallbacks();
        boolean completedBeforeAccepted = handle.completion().isDone();
        scheduler.advanceTime(100);
        scheduler.runDueTasks();
        scheduler.runMainTasks();

        assertAll(
                () -> assertEquals(0, callbacksBeforeAccepted,
                        "submitted verification must not run inline"),
                () -> assertFalse(completedBeforeAccepted),
                () -> assertEquals(1, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(1, queueing.laterRejections),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally())
        );
    }

    @Test
    void queueThenThrowFinishRunsAcceptedCallbackExactlyOnce() {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        ReloadHandle handle = bridge.reload(request(5_000));
        runOffMain(handle::cancel);
        completeLoadOnWorker();
        queueing.armMain();
        scheduler.runMainTasks();

        int finishAfterAcceptedDrain = observation(handle).finishCallbacks();
        scheduler.runMainTasks();

        assertAll(
                () -> assertEquals(1, finishAfterAcceptedDrain,
                        "accepted finish must execute once, not inline plus queued"),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(1, queueing.mainRejections),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally())
        );
    }

    @Test
    void queueThenThrowRetryLeavesAcceptedCallbackQueued() {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        AlwaysFailCloseHandler handler = new AlwaysFailCloseHandler();
        access.useExactManagedCapture(handler);
        try (EscalationLog log = new EscalationLog()) {
            ReloadHandle handle = bridge.reload(request(100));
            AtomicInteger completions = new AtomicInteger();
            handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
            runOffMain(() -> {
                access.managedCapture.open();
                Throwable failure = closeFailure(access.managedCapture);
                access.loadFuture.completeExceptionally(failure);
                handler.stop();
            });
            scheduler.runMainTasks();
            scheduler.advanceTime(100);
            queueing.armLater();
            scheduler.runDueTasks();

            assertEquals(0, observation(handle).retryCallbacks(),
                    "submitted retry must not run inline");
            assertEquals(1, observation(handle).retentionRetries());
            scheduler.advanceTime(10);
            scheduler.runDueTasks();
            pumpMainSlices(2);

            assertAll(
                    () -> assertEquals(1, observation(handle).terminationCallbacks()),
                    () -> assertEquals(1, observation(handle).verificationCallbacks()),
                    () -> assertEquals(1, observation(handle).finishCallbacks()),
                    () -> assertEquals(3, observation(handle).retryCallbacks()),
                    () -> assertEquals(3, observation(handle).retentionRetries()),
                    () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(1, observation(handle).escalationLogs()),
                    () -> assertEquals(1, log.blockedCount()),
                    () -> assertEquals(0, queueing.mainRejections),
                    () -> assertEquals(1, queueing.laterRejections),
                    () -> assertFalse(observation(handle).rejectionRecorded()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, completions.get()),
                    () -> assertFalse(handle.completion().isDone())
            );
        }
    }

    @Test
    void openFailureCleanupSuccessAllowsExactlyOneExceptionalCompletion() {
        OpenFailureHandler handler = new OpenFailureHandler();
        access.useExactManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger remainingRegistrations = new AtomicInteger(-1);

        runOffMain(() -> {
            Throwable failure = openFailure(access.managedCapture);
            remainingRegistrations.set(identityCountOnCurrentThread(handler));
            access.loadFuture.completeExceptionally(failure);
            // Core-1 has no automatic cleanup. Clean its real ThreadLocal directly without
            // changing the capture's published state, so the main-side RED remains visible.
            handler.stop();
        });
        runMainVerification(100);
        pumpMainSlices(4);

        assertAll(
                () -> assertEquals(1, handler.closeCalls,
                        "open failure after registration must trigger one cleanup close"),
                () -> assertEquals(0, remainingRegistrations.get(),
                        "successful cleanup must prove zero identities on the owner thread"),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        access.managedCapture.retentionStatus().state()),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertTrue(access.managedCapture.retentionStatus().failures()
                        .contains(handler.openFailure)),
                () -> assertTrue(handle.completion().isCompletedExceptionally()),
                () -> assertSame(handler.openFailure, completionFailure(handle)),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, observation(handle).retryCallbacks())
        );
    }

    @Test
    void openCleanupFailureStaysBlockedAndSharesCumulativeRetryBudget() {
        OpenFailureHandler handler = new OpenFailureHandler();
        handler.failClose = true;
        ModernSkriptBridge.ManagedLogCapture capture =
                new ModernSkriptBridge.ManagedLogCapture(handler);
        try {
            Throwable openFailure = openFailure(capture);
            assertSame(handler.openFailure, openFailure);
            assertEquals(1, handler.closeCalls,
                    "open cleanup gets one immediate delegate attempt");
            assertEquals(1, identityCountOnCurrentThread(handler));
            assertFalse(capture.retentionStatus().quiescent());

            Throwable second = closeFailure(capture);
            assertNotNull(second);
            assertEquals(2, handler.closeCalls,
                    "a later invocation may use only the one remaining delegate attempt");
            Throwable third = closeFailure(capture);
            assertNotNull(third);
            assertEquals(2, handler.closeCalls,
                    "the cumulative two-attempt generation bound must be enforced");
            assertEquals(1, identityCountOnCurrentThread(handler));
            assertFalse(capture.retentionStatus().quiescent());
            assertTrue(capture.retentionStatus().failures().contains(handler.openFailure));
            assertTrue(capture.retentionStatus().failures().contains(handler.closeFailure));
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void closeRetryBudgetIsCumulativeAcrossInvocations() {
        OutOfOrderFirstCloseHandler handler = new OutOfOrderFirstCloseHandler(false);
        ModernSkriptBridge.ManagedLogCapture capture =
                new ModernSkriptBridge.ManagedLogCapture(handler);
        try {
            capture.open();
            Throwable first = closeFailure(capture);
            assertNotNull(first);
            assertEquals(1, handler.closeCalls);
            assertEquals(List.of(handler.unrelated, handler), handlersOnCurrentThread(),
                    "out-of-order refusal must preserve both handlers");

            handler.unrelated.stop();
            Throwable second = closeFailure(capture);
            assertNotNull(second);
            Throwable third = closeFailure(capture);
            assertNotNull(third);

            assertEquals(2, handler.closeCalls,
                    "later invocations must not receive a fresh two-attempt budget");
            assertEquals(1, identityCountOnCurrentThread(handler));
            assertFalse(capture.retentionStatus().quiescent());
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void outOfOrderRefusalDoesNotConsumeBudgetAndLaterCloseRecovers() {
        OutOfOrderFirstCloseHandler handler = new OutOfOrderFirstCloseHandler(true);
        ModernSkriptBridge.ManagedLogCapture capture =
                new ModernSkriptBridge.ManagedLogCapture(handler);
        try {
            capture.open();
            assertNotNull(closeFailure(capture));
            assertEquals(1, handler.closeCalls);
            handler.unrelated.stop();

            closeFailure(capture);
            assertEquals(2, handler.closeCalls);
            assertEquals(0, identityCountOnCurrentThread(handler));
            assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                    capture.retentionStatus().state());
            assertTrue(capture.retentionStatus().quiescent());
            assertFalse(capture.retentionStatus().failures().isEmpty(),
                    "recovery must retain the earlier protocol/close failures");
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void closeAfterRetryBoundCanProveExternalEmptyWithoutDelegating() {
        AlwaysFailCloseHandler handler = new AlwaysFailCloseHandler();
        ModernSkriptBridge.ManagedLogCapture capture =
                new ModernSkriptBridge.ManagedLogCapture(handler);
        try {
            capture.open();
            assertNotNull(closeFailure(capture));
            assertEquals(2, handler.closeCalls);
            assertEquals(1, identityCountOnCurrentThread(handler));

            handler.stop();
            assertNotNull(closeFailure(capture));

            assertEquals(2, handler.closeCalls,
                    "post-bound inspection must not delegate another close");
            assertEquals(0, identityCountOnCurrentThread(handler));
            assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                    capture.retentionStatus().state());
            assertTrue(capture.retentionStatus().quiescent());
            assertFalse(capture.retentionStatus().failures().isEmpty());
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void externallyDeregisteredCloseConfirmsEmptyAndCompletesExceptionally() {
        TrackingHandler handler = new TrackingHandler();
        access.useExactManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicReference<ModernSkriptBridge.RegistrationState> closeState =
                new AtomicReference<>();

        runOffMain(() -> {
            access.managedCapture.open();
            handler.stop(); // External deregistration before the managed close invocation.
            Throwable failure = closeFailure(access.managedCapture);
            closeState.set(access.managedCapture.retentionStatus().state());
            access.loadFuture.completeExceptionally(failure);
        });
        runMainVerification(100);
        pumpMainSlices(4);

        assertAll(
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        closeState.get(),
                        "zero identities proven by inspection is CONFIRMED_EMPTY, not UNKNOWN"),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertFalse(access.managedCapture.retentionStatus().failures().isEmpty()),
                () -> assertTrue(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, observation(handle).retryCallbacks())
        );
    }

    @Test
    void laterInspectionRecoveryAllowsConfirmedClose() throws Exception {
        FlakyHandlerList flaky = new FlakyHandlerList();
        HandlerList original = replaceCurrentHandlers(flaky);
        ArmInspectionFailureHandler handler = new ArmInspectionFailureHandler(flaky);
        ModernSkriptBridge.ManagedLogCapture capture =
                new ModernSkriptBridge.ManagedLogCapture(handler);
        try {
            assertNotNull(openFailure(capture));
            assertEquals(1, flaky.failures);
            assertEquals(1, identityCountOnCurrentThread(handler));

            flaky.failNext();
            assertNotNull(closeFailure(capture));
            assertEquals(0, handler.closeCalls,
                    "failed inspection must not delegate close");
            closeFailure(capture);
            assertEquals(1, handler.closeCalls,
                    "a later successful inspection must recover registration and permit close");
            assertEquals(0, identityCountOnCurrentThread(handler));
            assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                    capture.retentionStatus().state());
            assertTrue(capture.retentionStatus().quiescent());
            assertFalse(capture.retentionStatus().failures().isEmpty());
        } finally {
            clearCurrentThreadHandlers();
            restoreCurrentHandlers(original);
        }
    }

    @Test
    void sealLogAllFailureCannotRetryOrLoseOriginalFailure() {
        assertSideEffectFailureIsSealed(true);
    }

    @Test
    void sealIsAsyncFailureCannotRetryOrLoseOriginalFailure() {
        assertSideEffectFailureIsSealed(false);
    }

    @Test
    void sealRefusesLateOpenAndCloseDuringReportAccess() throws Exception {
        access.useManagedCapture = true;
        ReloadHandle handle = bridge.reload(request(100));
        Node node = node(config(temp.resolve(SCRIPT)), 6);
        runOffMain(() -> {
            access.managedCapture.open();
            access.managedHandler.log(new LogEntry(Level.SEVERE, "initial", node));
            access.managedCapture.close();
            access.loadFuture.complete(new ScriptInfo());
        });

        List<Throwable> lateFailures = new CopyOnWriteArrayList<>();
        access.loadedScriptsHook = () -> {
            boolean opened = false;
            try {
                access.managedCapture.open();
                opened = true;
            } catch (Throwable throwable) {
                lateFailures.add(throwable);
            }
            if (opened) {
                access.managedHandler.log(new LogEntry(Level.SEVERE, "late", node));
            }
            try {
                access.managedCapture.close();
            } catch (Throwable throwable) {
                lateFailures.add(throwable);
            }
        };

        try {
            runMainVerification(100);

            assertAll(
                    () -> assertTrue(handle.completion().isDone()),
                    () -> assertFalse(handle.completion().isCompletedExceptionally()),
                    () -> assertTrue(access.managedCapture.isSealed()),
                    () -> assertEquals(2, lateFailures.size(),
                            "late open and close must both be refused after the seal"),
                    () -> assertEquals(2, access.managedCapture.lateCallbackFailures().size()),
                    () -> assertEquals(1, access.managedHandler.getLog().size(),
                            "late entries must not mutate the arbitrated retention snapshot"),
                    () -> assertEquals(1, access.loggedEntries.size(),
                            "only the pre-seal entry may be printed"),
                    () -> assertEquals("initial", access.loggedEntries.get(0).getMessage()),
                    () -> assertEquals(1, access.logAllCalls)
            );
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void logCaptureOnlyProxyIsLegacyMainManagedCompatibility() {
        assertLegacyProxyCompatibility(false);
    }

    @Test
    void dualInterfaceProxyIsLegacyMainManagedCompatibility() {
        assertLegacyProxyCompatibility(true);
    }

    @Test
    void synchronousSkriptLoadStaysOnMainButVerificationIsDeferred() {
        access.async = false;
        access.completeInline = true;

        ReloadHandle handle = bridge.reload(request(250));
        boolean completedBeforeVerification = handle.completion().isDone();
        scheduler.runMainTasks();
        boolean completedBeforeDelay = handle.completion().isDone();
        scheduler.advanceTime(249);
        scheduler.runDueTasks();
        boolean completedEarly = handle.completion().isDone();
        scheduler.advanceTime(1);
        scheduler.runMainTasks();

        ReloadReport report = handle.completion().getNow(null);
        assertAll(
                () -> assertFalse(completedBeforeVerification),
                () -> assertFalse(completedBeforeDelay),
                () -> assertFalse(completedEarly),
                () -> assertNotNull(report),
                () -> assertTrue(report.structured()),
                () -> assertEquals(1, access.loadCalls),
                () -> assertEquals(List.of(true), access.loadMainFlags),
                () -> assertEquals(0, access.loadFuture.getCalls),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void cancellationWhileLoaderIsAliveWaitsForTerminationAndCleansUpExactlyOnce() {
        ReloadHandle handle = bridge.reload(request(5_000));
        boolean completedWhileAlive = handle.completion().isDone();
        int stopsWhileAlive = access.capture.stopCalls;

        runOffMain(() -> {
            handle.cancel();
            handle.cancel();
        });
        boolean completedOnCancellation = handle.completion().isDone();
        completeLoadOnWorker();
        scheduler.runMainTasks();
        scheduler.advanceTime(5_000);
        scheduler.runDueTasks();

        assertAll(
                () -> assertFalse(completedWhileAlive),
                () -> assertEquals(0, stopsWhileAlive),
                () -> assertFalse(completedOnCancellation),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(0, scheduler.pendingTaskCount()),
                () -> assertEquals(0, access.loadFuture.getCalls)
        );
    }

    @Test
    void cancellationDuringVerificationSkipsRemainingDelayAndCleansUpExactlyOnce() {
        ReloadHandle handle = bridge.reload(request(5_000));
        completeLoadOnWorker();
        scheduler.runMainTasks();
        boolean pendingDuringWindow = !handle.completion().isDone();
        int stopsBeforeCancel = access.capture.stopCalls;

        runOffMain(() -> {
            handle.cancel();
            handle.cancel();
        });
        scheduler.runMainTasks();
        boolean completedAfterMainCleanup = handle.completion().isDone();
        scheduler.advanceTime(5_000);
        scheduler.runDueTasks();

        assertAll(
                () -> assertTrue(pendingDuringWindow),
                () -> assertEquals(0, stopsBeforeCancel),
                () -> assertTrue(completedAfterMainCleanup),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(0, scheduler.pendingTaskCount()),
                () -> assertEquals(0, access.loadFuture.getCalls)
        );
    }

    @Test
    void exceptionalLoadCompletionCleansUpOnMainWithDiagnostic() {
        ReloadHandle handle = bridge.reload(request(0));
        boolean completedWhileAlive = handle.completion().isDone();
        int stopsWhileAlive = access.capture.stopCalls;
        int getLogBeforeWorker = access.capture.getLogCalls;
        int stopBeforeWorker = access.capture.stopCalls;
        int logAllBeforeWorker = access.logAllCalls;

        runOffMain(() -> access.loadFuture.completeExceptionally(
                new IllegalStateException("boom")));
        int getLogAfterWorker = access.capture.getLogCalls;
        int stopAfterWorker = access.capture.stopCalls;
        int logAllAfterWorker = access.logAllCalls;
        scheduler.runMainTasks();

        ReloadReport report = handle.completion().getNow(null);
        assertAll(
                () -> assertFalse(completedWhileAlive),
                () -> assertEquals(0, stopsWhileAlive),
                () -> assertEquals(getLogBeforeWorker, getLogAfterWorker),
                () -> assertEquals(stopBeforeWorker, stopAfterWorker),
                () -> assertEquals(logAllBeforeWorker, logAllAfterWorker),
                () -> assertNotNull(report),
                () -> assertTrue(report.diagnostics().stream().anyMatch(diagnostic ->
                        diagnostic.path() == null
                                && diagnostic.line() == null
                                && "error".equals(diagnostic.severity())
                                && diagnostic.message().contains("IllegalStateException: boom"))),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString),
                () -> assertEquals(0, access.loadFuture.getCalls)
        );
    }

    @Test
    void diagnosticsRetainManagedPathLineAndLoadedAfter() throws Exception {
        Config scriptConfig = config(temp.resolve(SCRIPT));
        Node node = node(scriptConfig, 37);
        access.capture.entries.add(new LogEntry(Level.SEVERE, "bad syntax", node));
        access.loaded = Set.of(new Script(config(temp.resolve(ALREADY_LOADED)), List.of()));
        ReloadRequest request = new ReloadRequest(
                List.of(SCRIPT), List.of(), List.of(SCRIPT, ALREADY_LOADED), false, 100);

        ReloadHandle handle = bridge.reload(request);
        completeLoadOnWorker();
        scheduler.runMainTasks();
        scheduler.advanceTime(100);
        scheduler.runMainTasks();

        ReloadReport report = handle.completion().getNow(null);
        assertNotNull(report);
        Diagnostic diagnostic = report.diagnostics().stream()
                .filter(candidate -> "bad syntax".equals(candidate.message()))
                .findFirst()
                .orElseThrow();
        assertAll(
                () -> assertEquals(SCRIPT, diagnostic.path()),
                () -> assertEquals(37, diagnostic.line()),
                () -> assertEquals("error", diagnostic.severity()),
                () -> assertEquals(Set.of(ALREADY_LOADED), report.loadedAfter()),
                () -> assertEquals(1, access.loggedEntries.size()),
                () -> assertSame(access.capture.entries.get(0), access.loggedEntries.get(0)),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void cancelAfterCompletionLeavesReportAndCleanupUnchanged() {
        ReloadHandle handle = bridge.reload(request(0));
        completeLoadOnWorker();
        scheduler.runMainTasks();
        ReloadReport report = handle.completion().getNow(null);
        assertNotNull(report);
        int stopCalls = access.capture.stopCalls;

        handle.cancel();
        scheduler.runMainTasks();

        assertAll(
                () -> assertSame(report, handle.completion().getNow(null)),
                () -> assertEquals(stopCalls, access.capture.stopCalls),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    @Test
    void reloadRejectsAWorkerBeforeTouchingSkript() {
        runOffMain(() -> assertThrows(
                IllegalStateException.class, () -> bridge.reload(request(0))));
        assertEquals(0, access.startCalls);
        assertEquals(0, access.loadCalls);
    }

    @Test
    void offMainTerminationRejectionAfterCooperativeCancelIsRetriedByMainClose() {
        RejectingScheduler rejecting = useRejectingScheduler(true);
        ReloadHandle handle = bridge.reload(request(5_000));
        runOffMain(handle::cancel);
        completeLoadOnWorker();

        boolean completedBeforeMainClose = handle.completion().isDone();
        int stopsBeforeMainClose = access.capture.stopCalls;
        handle.cancel();
        handle.cancel();

        assertAll(
                () -> assertTrue(rejecting.rejections.get() > 0),
                () -> assertFalse(completedBeforeMainClose),
                () -> assertEquals(0, stopsBeforeMainClose),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void offMainCancelRejectionDuringVerificationIsRetriedByMainClose() {
        RejectingScheduler rejecting = useRejectingScheduler(false);
        ReloadHandle handle = bridge.reload(request(5_000));
        completeLoadOnWorker();
        scheduler.runMainTasks();
        boolean pendingDuringWindow = !handle.completion().isDone();
        rejecting.rejecting(true);

        runOffMain(handle::cancel);
        boolean completedBeforeMainClose = handle.completion().isDone();
        handle.cancel();
        handle.cancel();

        assertAll(
                () -> assertTrue(pendingDuringWindow),
                () -> assertTrue(rejecting.rejections.get() > 0),
                () -> assertFalse(completedBeforeMainClose),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void mainShutdownCancelStopsRetentionAndLateRejectionNeedsNoOffMainCleanup() {
        RejectingScheduler rejecting = useRejectingScheduler(true);
        ReloadHandle handle = bridge.reload(request(5_000));

        handle.cancel();
        boolean completedWhileLoadWasAlive = handle.completion().isDone();
        int stopsAfterMainCancel = access.capture.stopCalls;
        completeLoadOnWorker();
        boolean completedAfterLateTermination = handle.completion().isDone();
        handle.cancel();
        handle.cancel();

        assertAll(
                () -> assertFalse(completedWhileLoadWasAlive),
                () -> assertEquals(1, stopsAfterMainCancel),
                () -> assertTrue(rejecting.rejections.get() > 0),
                () -> assertTrue(completedAfterLateTermination),
                () -> assertTrue(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(0, access.capture.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void terminationDuringMainStopIsRecheckedBeforeCloseReturns() {
        RejectingScheduler rejecting = useRejectingScheduler(true);
        ReloadHandle handle = bridge.reload(request(5_000));

        terminateWhileStopIsBlocked(handle);
        assertTrue(handle.completion().isDone(), "completion stranded after main close");
        boolean exceptional = handle.completion().isCompletedExceptionally();
        handle.cancel();

        assertAll(
                () -> assertTrue(rejecting.rejections.get() > 0),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertTrue(access.capture.getLogCalls <= 1),
                () -> assertTrue(access.logAllCalls <= 1),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString),
                () -> {
                    if (!exceptional) {
                        assertEquals(1, access.capture.getLogCalls);
                        assertEquals(1, access.logAllCalls);
                    }
                }
        );
    }

    @Test
    void stopFailureDuringTerminationAlsoFinishesAfterMainClose() {
        RejectingScheduler rejecting = useRejectingScheduler(true);
        access.capture.failStop(new IllegalStateException("stop failed"));
        ReloadHandle handle = bridge.reload(request(5_000));

        terminateWhileStopIsBlocked(handle);
        assertTrue(handle.completion().isDone(), "stop-failure exit stranded completion");
        assertTrue(handle.completion().isCompletedExceptionally());
        handle.cancel();

        assertAll(
                () -> assertTrue(rejecting.rejections.get() > 0),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertTrue(access.capture.getLogCalls <= 1),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void mainSchedulerRejectionRunsTerminationAndCleanupDirectly() {
        RejectingScheduler rejecting = useRejectingScheduler(true);
        access.completeInline = true;

        ReloadHandle handle = bridge.reload(request(5_000));

        assertAll(
                () -> assertTrue(rejecting.rejections.get() > 0),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void cooperativeCancelCannotOvertakeRecordedExceptionalTermination() {
        BlockingSubmissionScheduler blocking = useBlockingSubmissionScheduler();
        ReloadHandle handle = bridge.reload(request(5_000));
        assertFalse(handle.completion().isDone(), "completed while load was alive");

        AtomicReference<Throwable> terminationFailure = new AtomicReference<>();
        Thread terminationWorker = new Thread(() -> {
            try {
                access.loadFuture.completeExceptionally(new IllegalStateException("boom"));
            } catch (Throwable throwable) {
                terminationFailure.set(throwable);
            }
        }, "modern-bridge-termination-order-worker");
        terminationWorker.start();

        ReloadReport reportBeforeRelease;
        try {
            // The worker is inside runOnMain after recording actual termination,
            // but before its termination task reaches the main queue.
            awaitLatch(blocking.submissionEntered);
            runOffMain(handle::cancel);
            scheduler.runMainTasks();
            reportBeforeRelease = handle.completion().getNow(null);
        } finally {
            blocking.releaseSubmission.countDown();
            joinWorker(terminationWorker);
        }
        if (terminationFailure.get() != null) {
            throw new AssertionError("termination worker failed", terminationFailure.get());
        }

        scheduler.runMainTasks();
        ReloadReport report = handle.completion().getNow(null);
        runOffMain(handle::cancel);
        handle.cancel();
        scheduler.runMainTasks();

        assertNotNull(report, "completion stranded after termination and repeated cancel");
        assertAll(
                () -> assertTrue(report.diagnostics().stream().anyMatch(diagnostic ->
                        diagnostic.path() == null
                                && diagnostic.line() == null
                                && "error".equals(diagnostic.severity())
                                && diagnostic.message().contains("IllegalStateException: boom"))),
                () -> {
                    if (reportBeforeRelease != null) {
                        assertSame(reportBeforeRelease, report,
                                "late termination processing replaced an early report");
                    }
                },
                () -> assertSame(report, handle.completion().getNow(null)),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(0, scheduler.pendingTaskCount()),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    @Test
    void repeatedCooperativeCancelAfterTerminationRejectionProcessesSuccessFirst() {
        RejectingScheduler rejecting = useRejectingScheduler(false);
        ReloadHandle handle = bridge.reload(request(5_000));
        assertFalse(handle.completion().isDone(), "completed while load was alive");

        // The first cooperative cancel marks cancellation while work is alive.
        runOffMain(handle::cancel);
        rejecting.rejecting(true);
        completeLoadOnWorker();
        assertAll(
                () -> assertTrue(rejecting.rejections.get() > 0),
                () -> assertFalse(handle.completion().isDone(),
                        "completed after rejected termination submission")
        );

        // Retry is accepted, but must process the recorded successful
        // termination before constructing the report.
        rejecting.rejecting(false);
        runOffMain(handle::cancel);
        scheduler.runMainTasks();
        ReloadReport report = handle.completion().getNow(null);
        runOffMain(handle::cancel);
        handle.cancel();
        scheduler.runMainTasks();

        assertNotNull(report, "completion stranded after accepted repeated cancel");
        assertAll(
                () -> assertTrue(report.reloaded(),
                        "report omitted the recorded successful reload state"),
                () -> assertSame(report, handle.completion().getNow(null)),
                () -> assertEquals(1, access.capture.getLogCalls),
                () -> assertEquals(1, access.capture.stopCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(0, scheduler.pendingTaskCount()),
                () -> assertTrue(access.offMainCalls.isEmpty(), access.offMainCalls::toString)
        );
    }

    private void assertSideEffectFailureIsSealed(boolean failLogAll) {
        access.useManagedCapture = true;
        ReloadHandle handle = bridge.reload(request(100));
        completeRealManagedLoadOnWorker();
        RuntimeException original = new IllegalStateException(
                failLogAll ? "injected logAll failure" : "injected isAsync failure");
        AtomicReference<Throwable> lateOpen = new AtomicReference<>();
        Runnable lateOpenHook = () -> {
            try {
                access.managedCapture.open();
            } catch (Throwable throwable) {
                lateOpen.set(throwable);
            }
        };
        if (failLogAll) {
            access.logAllHook = lateOpenHook;
            access.logAllFailure = original;
        } else {
            access.isAsyncHook = lateOpenHook;
            access.isAsyncFailure = original;
        }

        try {
            runMainVerification(100);
            // Core-1 resets cleanupStarted here. Recover its late registration so the
            // RED proves a second print; core-2 refuses the late open and never retries.
            if (access.managedCapture.retentionStatus().state()
                    == ModernSkriptBridge.RegistrationState.CONFIRMED_REGISTERED) {
                try {
                    access.managedCapture.close();
                } catch (Throwable ignored) {
                    // Preserved for the assertions below.
                }
            }
            pumpMainSlices(4);

            assertAll(
                    () -> assertTrue(access.managedCapture.isSealed()),
                    () -> assertNotNull(lateOpen.get(),
                            "late open must be refused after terminal arbitration"),
                    () -> assertEquals(1, access.managedCapture.lateCallbackFailures().size()),
                    () -> assertEquals(0, identityCountOnCurrentThread(access.managedHandler),
                            "refused late open must not register on main"),
                    () -> assertEquals(1, access.logAllCalls,
                            "a side-effect failure must never repeat logAll"),
                    () -> assertTrue(handle.completion().isCompletedExceptionally()),
                    () -> assertSame(original, completionFailure(handle),
                            "the original side-effect failure must not be lost"),
                    () -> assertEquals(0, observation(handle).retryCallbacks()),
                    () -> assertEquals(1, observation(handle).finishCallbacks())
            );
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void core3WatchdogCannotFinishTwentyNineSecondTerminationBeforeVerificationDue() {
        TrackingHandler handler = new TrackingHandler();
        access.useExactManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(5_000));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        runOffMain(() -> {
            access.managedCapture.open();
            access.managedCapture.close();
        });

        scheduler.clock().setMillis(29_000);
        runOffMain(() -> access.loadFuture.complete(new ScriptInfo()));
        scheduler.runMainTasks();
        int loadedScriptsBeforeFinish = access.loadedScriptsCalls;

        scheduler.clock().setMillis(30_000);
        scheduler.runDueTasks();

        assertAll(
                () -> assertEquals(0, handler.getLogCalls,
                        "30s watchdog must not read retention during the verification window"),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(loadedScriptsBeforeFinish, access.loadedScriptsCalls),
                () -> assertEquals(0, observation(handle).finishCallbacks()),
                () -> assertEquals(0, completions.get()),
                () -> assertFalse(handle.completion().isDone())
        );

        scheduler.clock().setMillis(34_000);
        scheduler.runDueTasks();
        scheduler.runMainTasks();

        assertAll(
                () -> assertEquals(1, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally())
        );
    }

    @Test
    void core3CancellationAuthorityRecoversOnSuccessorWatchdogWithoutVerificationDelay() {
        assertAuthorizedFinishRecoversOnSuccessorWatchdog(false);
    }

    @Test
    void core3MainShutdownAuthorityRecoversOnSuccessorWatchdogWithoutVerificationDelay() {
        assertAuthorizedFinishRecoversOnSuccessorWatchdog(true);
    }

    private void assertAuthorizedFinishRecoversOnSuccessorWatchdog(boolean mainShutdown) {
        TrackingHandler handler = new TrackingHandler();
        access.useExactManagedCapture(handler);
        try (EscalationLog log = new EscalationLog()) {
            ReloadHandle handle = bridge.reload(request(120_000));
            AtomicInteger completions = new AtomicInteger();
            handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
            CountDownLatch opened = new CountDownLatch(1);
            CountDownLatch close = new CountDownLatch(1);
            CountDownLatch closed = new CountDownLatch(1);
            AtomicReference<Throwable> workerFailure = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    access.managedCapture.open();
                    access.loadFuture.complete(new ScriptInfo());
                    opened.countDown();
                    awaitLatch(close);
                    access.managedCapture.close();
                    closed.countDown();
                } catch (Throwable throwable) {
                    workerFailure.set(throwable);
                    opened.countDown();
                    closed.countDown();
                } finally {
                    clearCurrentThreadHandlers();
                }
            }, "modern-bridge-core3-authorized-recovery");
            worker.start();
            try {
                awaitLatch(opened);
                scheduler.runMainTasks();

                scheduler.clock().setMillis(30_000);
                scheduler.runDueTasks();
                pumpMainSlices(3);
                assertEquals(RetentionEscalationState.ESCALATED, observation(handle).state());
                assertEquals(1, log.blockedCount());

                if (mainShutdown) handle.cancel();
                else runOffMain(handle::cancel);
                scheduler.runMainTasks();
                close.countDown();
                awaitLatch(closed);

                assertAll(
                        () -> assertEquals(0, handler.getLogCalls),
                        () -> assertEquals(0, access.logAllCalls),
                        () -> assertEquals(0, completions.get()),
                        () -> assertFalse(handle.completion().isDone())
                );

                scheduler.clock().setMillis(60_000);
                scheduler.runDueTasks();
                scheduler.runMainTasks();

                assertAll(
                        () -> assertNull(workerFailure.get()),
                        () -> assertEquals(0, observation(handle).verificationCallbacks(),
                                "authorized recovery must skip the remaining verification delay"),
                        () -> assertEquals(2, observation(handle).finishCallbacks()),
                        () -> assertEquals(1, handler.getLogCalls),
                        () -> assertEquals(1, access.logAllCalls),
                        () -> assertEquals(1, access.isAsyncCalls),
                        () -> assertEquals(1, completions.get()),
                        () -> assertEquals(1, observation(handle).escalationLogs()),
                        () -> assertEquals(1, log.blockedCount()),
                        () -> assertTrue(handle.completion().isDone()),
                        () -> assertFalse(handle.completion().isCompletedExceptionally())
                );
            } finally {
                close.countDown();
                joinWorker(worker);
                clearCurrentThreadHandlers();
            }
        }
    }

    @Test
    void core3WatchdogRecoversWithoutFutureCompletionThenStartsNewBlockedEpisode() {
        TrackingHandler handler = new TrackingHandler();
        access.useExactManagedCapture(handler);
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch close = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        CountDownLatch reopen = new CountDownLatch(1);
        CountDownLatch reopened = new CountDownLatch(1);
        CountDownLatch cleanup = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                access.managedCapture.open();
                opened.countDown();
                awaitLatch(close);
                access.managedCapture.close();
                closed.countDown();
                awaitLatch(reopen);
                access.managedCapture.open();
                reopened.countDown();
                awaitLatch(cleanup);
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
                opened.countDown();
                closed.countDown();
                reopened.countDown();
            } finally {
                clearCurrentThreadHandlers();
            }
        }, "modern-bridge-core3-independent-recovery");

        try (EscalationLog log = new EscalationLog()) {
            ReloadHandle handle = bridge.reload(request(120_000));
            AtomicInteger completions = new AtomicInteger();
            handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
            int loadedScriptsBeforeRecovery = access.loadedScriptsCalls;
            worker.start();
            awaitLatch(opened);
            scheduler.clock().setMillis(30_000);
            scheduler.runDueTasks();
            pumpMainSlices(3);
            assertEquals(RetentionEscalationState.ESCALATED, observation(handle).state());
            assertEquals(1, log.blockedCount());

            close.countDown();
            awaitLatch(closed);
            scheduler.clock().setMillis(60_000);
            scheduler.runDueTasks();

            assertAll(
                    () -> assertEquals(RetentionEscalationState.RECOVERED,
                            observation(handle).state()),
                    () -> assertEquals(2, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(1, observation(handle).escalationLogs()),
                    () -> assertEquals(1, log.blockedCount()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(loadedScriptsBeforeRecovery, access.loadedScriptsCalls),
                    () -> assertEquals(0, completions.get()),
                    () -> assertFalse(handle.completion().isDone()),
                    () -> assertFalse(access.loadFuture.isDone(),
                            "recovery observation must not complete the load future")
            );

            reopen.countDown();
            awaitLatch(reopened);
            scheduler.clock().setMillis(90_000);
            scheduler.runDueTasks();

            assertAll(
                    () -> assertEquals(RetentionEscalationState.BLOCKED,
                            observation(handle).state()),
                    () -> assertEquals(3, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(1, observation(handle).escalationLogs()),
                    () -> assertEquals(1, log.blockedCount()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, completions.get()),
                    () -> assertFalse(handle.completion().isDone())
            );
        } finally {
            close.countDown();
            reopen.countDown();
            cleanup.countDown();
            joinWorker(worker);
            clearCurrentThreadHandlers();
        }
        assertNull(workerFailure.get());
    }

    @Test
    void core3WatchdogArmsAfterUnloadBeforeBlockingLoadScriptsDelegation() throws Exception {
        RecordingScheduler recording = new RecordingScheduler();
        scheduler = recording;
        access = new FakeAccess(scheduler);
        recording.events = access.events;
        bridge = new ModernSkriptBridge(null, temp, scheduler, access);
        access.useExactManagedCapture(new TrackingHandler());
        access.loaded = Set.of(new Script(config(temp.resolve(SCRIPT)), List.of()));
        CountDownLatch delegationEntered = new CountDownLatch(1);
        CountDownLatch releaseDelegation = new CountDownLatch(1);
        access.loadScriptsHook = () -> {
            delegationEntered.countDown();
            awaitLatch(releaseDelegation);
        };
        AtomicReference<ReloadHandle> handleReference = new AtomicReference<>();
        AtomicReference<Throwable> reloadFailure = new AtomicReference<>();
        Thread reloadThread = new Thread(() -> {
            try {
                handleReference.set(bridge.reload(request(120_000)));
            } catch (Throwable throwable) {
                reloadFailure.set(throwable);
            }
        }, "modern-bridge-core3-blocking-delegation");
        reloadThread.start();

        List<String> eventsAtDelegation;
        int pendingAtDelegation;
        int armsAtDelegation;
        try {
            awaitLatch(delegationEntered);
            eventsAtDelegation = List.copyOf(access.events);
            pendingAtDelegation = scheduler.pendingMainTaskCount();
            armsAtDelegation = recording.watchdogArms;
            // The thread acting as main is blocked inside delegation. This proof is event
            // order/arming only; it does not claim concurrent main-task execution.
        } finally {
            releaseDelegation.countDown();
            joinWorker(reloadThread);
        }

        assertAll(
                () -> assertNull(reloadFailure.get()),
                () -> assertEquals(List.of("unloadScripts", "watchdog-arm", "loadScripts"),
                        eventsAtDelegation),
                () -> assertEquals(1, armsAtDelegation),
                () -> assertEquals(1, pendingAtDelegation),
                () -> assertNotNull(handleReference.get()),
                () -> assertEquals(0, observation(handleReference.get()).watchdogCallbacks())
        );
    }

    @Test
    void core3ThrowAfterOpenIsInsideWatchdogLifetimeWithoutFinishAuthority() {
        TrackingHandler handler = new TrackingHandler();
        access.useExactManagedCapture(handler);
        try (EscalationLog log = new EscalationLog()) {
            access.loadScriptsHook = () -> {
                access.managedCapture.open();
                throw new IllegalStateException("injected delegation failure");
            };
            ReloadHandle handle = bridge.reload(request(120_000));
            AtomicInteger completions = new AtomicInteger();
            handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());

            scheduler.clock().setMillis(30_000);
            scheduler.runDueTasks();
            pumpMainSlices(3);

            assertAll(
                    () -> assertEquals(1, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(3, observation(handle).retryCallbacks()),
                    () -> assertEquals(RetentionEscalationState.ESCALATED,
                            observation(handle).state()),
                    () -> assertEquals(1, observation(handle).escalationLogs()),
                    () -> assertEquals(1, log.blockedCount()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, completions.get()),
                    () -> assertFalse(handle.completion().isDone())
            );
        } finally {
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void core3OpenMultiPopToZeroIsQuiescentAndCompletesExceptionallyOnce() {
        MultiPopOpenHandler handler = new MultiPopOpenHandler();
        access.useExactManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        AtomicReference<Throwable> openFailure = new AtomicReference<>();
        AtomicInteger remaining = new AtomicInteger(-1);

        runOffMain(() -> {
            access.managedCapture.open();
            Throwable failure = openFailure(access.managedCapture);
            openFailure.set(failure);
            remaining.set(identityCountOnCurrentThread(handler));
            access.loadFuture.completeExceptionally(failure);
        });
        runMainVerification(100);

        assertAll(
                () -> assertNotNull(openFailure.get()),
                () -> assertEquals(2, handler.openCalls),
                () -> assertEquals(0, remaining.get()),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        access.managedCapture.retentionStatus().state()),
                () -> assertTrue(access.managedCapture.retentionStatus().failures()
                        .contains(openFailure.get())),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isCompletedExceptionally()),
                () -> assertSame(openFailure.get(), completionFailure(handle)),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, observation(handle).retryCallbacks())
        );

        handle.cancel();
        scheduler.runMainTasks();
        assertEquals(1, completions.get(), "exceptional completion must be exactly once");
    }

    @Test
    void core3CloseMultiPopToZeroIsQuiescentAndCompletesExceptionallyOnce() {
        MultiPopCloseHandler handler = new MultiPopCloseHandler();
        access.useExactManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        AtomicInteger remaining = new AtomicInteger(-1);

        runOffMain(() -> {
            access.managedCapture.open();
            access.managedCapture.open();
            Throwable failure = closeFailure(access.managedCapture);
            closeFailure.set(failure);
            remaining.set(identityCountOnCurrentThread(handler));
            access.loadFuture.completeExceptionally(failure);
        });
        runMainVerification(100);

        assertAll(
                () -> assertNotNull(closeFailure.get()),
                () -> assertEquals(0, remaining.get()),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        access.managedCapture.retentionStatus().state()),
                () -> assertTrue(access.managedCapture.retentionStatus().failures()
                        .contains(closeFailure.get())),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isCompletedExceptionally()),
                () -> assertSame(closeFailure.get(), completionFailure(handle)),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, observation(handle).retryCallbacks())
        );
    }

    @Test
    void core3DuplicateGenerationExternalZeroResolvesAllAndPreservesUnrelatedHandler() {
        AlwaysFailCloseHandler handler = new AlwaysFailCloseHandler();
        access.useExactManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        AtomicReference<Throwable> duplicateFailure = new AtomicReference<>();
        AtomicReference<List<LogHandler>> remainingHandlers = new AtomicReference<>();

        runOffMain(() -> {
            access.managedCapture.open();
            closeFailure(access.managedCapture);
            access.managedCapture.open();
            closeFailure(access.managedCapture);
            while (identityCountOnCurrentThread(handler) > 0) handler.stop();
            LogHandler unrelated = unrelatedHandler();
            unrelated.open();
            Throwable failure = closeFailure(access.managedCapture);
            duplicateFailure.set(failure);
            remainingHandlers.set(handlersOnCurrentThread());
            access.loadFuture.completeExceptionally(failure);
        });
        runMainVerification(100);

        assertAll(
                () -> assertNotNull(duplicateFailure.get()),
                () -> assertEquals(4, handler.closeCalls,
                        "duplicate zero inspection must not consume another delegate attempt"),
                () -> assertEquals(1, remainingHandlers.get().size()),
                () -> assertFalse(remainingHandlers.get().contains(handler),
                        "external zero must leave no managed registration"),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        access.managedCapture.retentionStatus().state()),
                () -> assertTrue(access.managedCapture.retentionStatus().failures()
                        .contains(duplicateFailure.get())),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isCompletedExceptionally()),
                () -> assertSame(access.managedCapture.retentionStatus().failures().get(0),
                        completionFailure(handle)),
                () -> assertTrue(completionFailure(handle) != null
                        && List.of(completionFailure(handle).getSuppressed())
                        .contains(duplicateFailure.get())),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls)
        );

        handle.cancel();
        scheduler.runMainTasks();
        assertEquals(1, completions.get(), "duplicate-zero completion must be exactly once");
    }

    @Test
    void core3FirstZeroSuccessSurvivesSecondAndLaterInspectionFailures() {
        FlakyHandlerList flaky = new FlakyHandlerList();
        TrackingHandler handler = new TrackingHandler();
        access.useExactManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> laterFailure = new AtomicReference<>();
        AtomicBoolean quiescentAfterFirstZero = new AtomicBoolean();
        AtomicReference<List<LogHandler>> remainingHandlers = new AtomicReference<>();

        runOffMain(() -> {
            HandlerList original;
            try {
                original = replaceCurrentHandlers(flaky);
            } catch (Exception exception) {
                throw new AssertionError(exception);
            }
            try {
                access.managedCapture.open();
                handler.stop();
                LogHandler unrelated = unrelatedHandler();
                unrelated.open();
                flaky.failAfterSuccessfulReads(1);
                firstFailure.set(closeFailure(access.managedCapture));
                quiescentAfterFirstZero.set(
                        access.managedCapture.retentionStatus().quiescent());
                flaky.failNext();
                laterFailure.set(closeFailure(access.managedCapture));
                flaky.disarm();
                remainingHandlers.set(handlersOnCurrentThread());
                access.loadFuture.completeExceptionally(laterFailure.get());
            } finally {
                flaky.disarm();
                clearCurrentThreadHandlers();
                try {
                    restoreCurrentHandlers(original);
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            }
        });
        runMainVerification(100);

        assertAll(
                () -> assertNotNull(firstFailure.get()),
                () -> assertNotNull(laterFailure.get()),
                () -> assertTrue(quiescentAfterFirstZero.get(),
                        "a failed redundant second read must not erase the first zero proof"),
                () -> assertEquals(1, flaky.failures,
                        "only the deliberate later inspection should fail after the fix"),
                () -> assertEquals(1, remainingHandlers.get().size()),
                () -> assertFalse(remainingHandlers.get().contains(handler)),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        access.managedCapture.retentionStatus().state()),
                () -> assertTrue(access.managedCapture.retentionStatus().failures()
                        .contains(laterFailure.get())),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls)
        );
    }

    @Test
    void core3DirectZeroClearsOnlyItsOwnThreadAndPreservesOtherThreadUntilProven() {
        AlwaysFailCloseHandler handler = new AlwaysFailCloseHandler();
        ModernSkriptBridge.ManagedLogCapture capture =
                new ModernSkriptBridge.ManagedLogCapture(handler);
        LogHandler mainUnrelated = unrelatedHandler();
        capture.open();
        closeFailure(capture);
        capture.open();
        closeFailure(capture);
        while (identityCountOnCurrentThread(handler) > 0) handler.stop();
        mainUnrelated.open();

        CountDownLatch workerOpened = new CountDownLatch(1);
        CountDownLatch mainZeroDone = new CountDownLatch(1);
        CountDownLatch workerObserved = new CountDownLatch(1);
        CountDownLatch workerZero = new CountDownLatch(1);
        AtomicInteger workerRegistrationsAfterMainZero = new AtomicInteger(-1);
        AtomicReference<Throwable> mainFailure = new AtomicReference<>();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        AtomicReference<List<LogHandler>> mainHandlers = new AtomicReference<>();
        AtomicReference<List<LogHandler>> workerHandlers = new AtomicReference<>();
        AtomicReference<Throwable> threadFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                capture.open();
                workerOpened.countDown();
                awaitLatch(mainZeroDone);
                workerRegistrationsAfterMainZero.set(identityCountOnCurrentThread(handler));
                workerObserved.countDown();
                awaitLatch(workerZero);
                while (identityCountOnCurrentThread(handler) > 0) handler.stop();
                LogHandler unrelated = unrelatedHandler();
                unrelated.open();
                workerFailure.set(closeFailure(capture));
                workerHandlers.set(handlersOnCurrentThread());
            } catch (Throwable throwable) {
                threadFailure.set(throwable);
                workerOpened.countDown();
                workerObserved.countDown();
            } finally {
                clearCurrentThreadHandlers();
            }
        }, "modern-bridge-core3-other-thread-zero");
        worker.start();

        try {
            awaitLatch(workerOpened);
            mainFailure.set(closeFailure(capture));
            mainHandlers.set(handlersOnCurrentThread());
            mainZeroDone.countDown();
            awaitLatch(workerObserved);
            boolean activeAfterMainZero = !capture.retentionStatus().quiescent();
            workerZero.countDown();
            joinWorker(worker);

            assertAll(
                    () -> assertNull(threadFailure.get()),
                    () -> assertNotNull(mainFailure.get()),
                    () -> assertNotNull(workerFailure.get()),
                    () -> assertEquals(1, workerRegistrationsAfterMainZero.get(),
                            "main-thread zero must not clear the worker's real registration"),
                    () -> assertTrue(activeAfterMainZero,
                            "the other thread must keep aggregate retention active"),
                    () -> assertEquals(List.of(mainUnrelated), mainHandlers.get()),
                    () -> assertEquals(1, workerHandlers.get().size()),
                    () -> assertFalse(workerHandlers.get().contains(handler)),
                    () -> assertTrue(capture.retentionStatus().quiescent(),
                            "each thread's own zero must resolve all of its generations"),
                    () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                            capture.retentionStatus().state()),
                    () -> assertTrue(capture.retentionStatus().failures()
                            .contains(mainFailure.get())),
                    () -> assertTrue(capture.retentionStatus().failures()
                            .contains(workerFailure.get()))
            );
        } finally {
            mainZeroDone.countDown();
            workerZero.countDown();
            joinWorker(worker);
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void core4PreDelegationInspectionFailurePreservesZeroAndCompletesExceptionally() {
        Core4OpenObservation observed = observeCore4OpenInspectionFailure(false);

        assertAll(
                () -> assertEquals(1, observed.openCalls(),
                        "the new open must fail before delegate open is invoked"),
                () -> assertNotNull(observed.openFailure()),
                () -> assertTrue(observed.status().quiescent()),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        observed.status().state()),
                () -> assertEquals(1, observed.completions()),
                () -> assertTrue(observed.handle().completion().isCompletedExceptionally()),
                () -> assertSame(observed.openFailure(), observed.completionFailure()),
                () -> assertEquals(1, observed.openFailure().getSuppressed().length,
                        "the non-delegated inspection failure must also record a protocol cause"),
                () -> assertTrue(observed.status().failures().contains(observed.openFailure())),
                () -> assertTrue(observed.openFailure().getSuppressed().length > 0
                        && observed.status().failures().contains(
                                observed.openFailure().getSuppressed()[0])),
                () -> assertEquals(1, observed.verificationCallbacks()),
                () -> assertEquals(1, observed.finishCallbacks()),
                () -> assertEquals(0, observed.retryCallbacks()),
                () -> assertEquals(0, observed.watchdogCallbacks()),
                () -> assertEquals(0, observed.getLogCalls()),
                () -> assertEquals(0, observed.logAllCalls()),
                () -> assertEquals(0, observed.isAsyncCalls())
        );
    }

    @Test
    void core4PostDelegationInspectionFailureRemainsUnknownWithoutTerminalDrain() {
        Core4OpenObservation observed = observeCore4OpenInspectionFailure(true);

        assertAll(
                () -> assertEquals(2, observed.openCalls(),
                        "the contrasting open must invoke delegate open before inspection fails"),
                () -> assertNotNull(observed.openFailure()),
                () -> assertFalse(observed.status().quiescent()),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.UNKNOWN,
                        observed.status().state()),
                () -> assertEquals(0, observed.completions()),
                () -> assertFalse(observed.handle().completion().isDone(),
                        "neither normal nor exceptional terminal drain is permitted"),
                () -> assertEquals(1, observed.verificationCallbacks()),
                () -> assertEquals(1, observed.finishCallbacks()),
                () -> assertEquals(3, observed.retryCallbacks()),
                () -> assertEquals(0, observed.watchdogCallbacks()),
                () -> assertEquals(1, observed.escalationLogs()),
                () -> assertEquals(1, observed.severeLogs()),
                () -> assertEquals(0, observed.getLogCalls()),
                () -> assertEquals(0, observed.logAllCalls()),
                () -> assertEquals(0, observed.isAsyncCalls())
        );
    }

    private record Core4OpenObservation(
            ReloadHandle handle,
            Throwable openFailure,
            int openCalls,
            int completions,
            int verificationCallbacks,
            int finishCallbacks,
            int retryCallbacks,
            int watchdogCallbacks,
            int escalationLogs,
            int severeLogs,
            int getLogCalls,
            int logAllCalls,
            int isAsyncCalls,
            ModernSkriptBridge.RetentionStatus status,
            Throwable completionFailure
    ) {
    }

    private Core4OpenObservation observeCore4OpenInspectionFailure(boolean failAfterDelegate) {
        FlakyHandlerList flaky = new FlakyHandlerList();
        ArmInspectionFailureHandler postDelegateHandler =
                failAfterDelegate ? new ArmInspectionFailureHandler(flaky) : null;
        TrackingHandler handler = failAfterDelegate
                ? postDelegateHandler : new TrackingHandler();
        access.useExactManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        AtomicReference<Throwable> openFailure = new AtomicReference<>();
        AtomicInteger openCalls = new AtomicInteger(-1);
        int severeLogs;

        try (EscalationLog log = new EscalationLog()) {
            runOffMain(() -> {
                HandlerList original = null;
                try {
                    if (postDelegateHandler != null) postDelegateHandler.armAfterOpen(false);
                    // Balanced open/close establishes a real same-thread direct-zero proof.
                    access.managedCapture.open();
                    access.managedCapture.close();
                    original = replaceCurrentHandlers(flaky);
                    if (postDelegateHandler != null) {
                        postDelegateHandler.armAfterOpen(true);
                    } else {
                        flaky.failNext();
                    }
                    Throwable failure = openFailure(access.managedCapture);
                    openFailure.set(failure);
                    openCalls.set(handler.openCalls);
                    access.loadFuture.completeExceptionally(failure);
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                } finally {
                    flaky.disarm();
                    clearCurrentThreadHandlers();
                    if (original != null) {
                        try {
                            restoreCurrentHandlers(original);
                        } catch (Exception exception) {
                            throw new AssertionError(exception);
                        }
                    }
                }
            });
            runMainVerification(100);
            pumpMainSlices(4);
            severeLogs = Math.toIntExact(log.blockedCount());
        }

        ModernSkriptBridge.RetentionObservation callbacks = observation(handle);
        return new Core4OpenObservation(
                handle,
                openFailure.get(),
                openCalls.get(),
                completions.get(),
                callbacks.verificationCallbacks(),
                callbacks.finishCallbacks(),
                callbacks.retryCallbacks(),
                callbacks.watchdogCallbacks(),
                callbacks.escalationLogs(),
                severeLogs,
                handler.getLogCalls,
                access.logAllCalls,
                access.isAsyncCalls,
                access.managedCapture.retentionStatus(),
                completionFailure(handle)
        );
    }

    @Test
    void matrixAMode0InlineMainAllOfGenerationsAndTerminalCounts() throws Exception {
        new MatrixRun(MatrixMode.INLINE_MAIN).run();
    }

    @Test
    void matrixAMode1AsyncAllOfFinalPairOnLastWorker() throws Exception {
        new MatrixRun(MatrixMode.ASYNC_LAST_WORKER).run();
    }

    @Test
    void matrixAMode1AsyncAllOfFinalPairOnMainAfterSupplierCompletion() throws Exception {
        new MatrixRun(MatrixMode.ASYNC_FINAL_MAIN).run();
    }

    private enum MatrixMode {
        INLINE_MAIN,
        ASYNC_LAST_WORKER,
        ASYNC_FINAL_MAIN
    }

    @Test
    void matrixARawSkriptLoggerCachedThenLogAllExactlyOnce() throws Exception {
        MatrixHandler handler = new MatrixHandler();
        ModernSkriptBridge.ManagedLogCapture capture =
                new ModernSkriptBridge.ManagedLogCapture(handler);
        List<LogEntry> entries = List.of(
                rawEntry(Level.WARNING, "matrix-raw-warning"),
                rawEntry(Level.SEVERE, "matrix-raw-severe"),
                rawEntry(Level.INFO, "matrix-raw-info"));
        List<String> consoleMessages = new CopyOnWriteArrayList<>();
        List<String> julMessages = new CopyOnWriteArrayList<>();
        org.bukkit.command.ConsoleCommandSender console =
                (org.bukkit.command.ConsoleCommandSender) Proxy.newProxyInstance(
                        ModernSkriptBridgeTest.class.getClassLoader(),
                        new Class<?>[]{org.bukkit.command.ConsoleCommandSender.class},
                        (proxy, method, args) -> {
                            if (method.getDeclaringClass() == Object.class) {
                                return matrixObjectMethod(proxy, method, args, "MatrixConsole");
                            }
                            if (method.getName().equals("sendMessage")) {
                                if (args[0] instanceof String message) {
                                    consoleMessages.add(message);
                                } else if (args[0] instanceof String[] messages) {
                                    consoleMessages.addAll(List.of(messages));
                                }
                                return null;
                            }
                            throw new AssertionError("unexpected console call: " + method);
                        });
        org.bukkit.Server server = (org.bukkit.Server) Proxy.newProxyInstance(
                ModernSkriptBridgeTest.class.getClassLoader(),
                new Class<?>[]{org.bukkit.Server.class},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return matrixObjectMethod(proxy, method, args, "MatrixServer");
                    }
                    if (method.getName().equals("getConsoleSender")) return console;
                    if (method.getName().equals("getLogger")) return ch.njol.skript.log.SkriptLogger.LOGGER;
                    throw new AssertionError("unexpected server call: " + method);
                });
        java.lang.reflect.Field serverField = org.bukkit.Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        Object originalServer = serverField.get(null);
        boolean originalUseParentHandlers = ch.njol.skript.log.SkriptLogger.LOGGER.getUseParentHandlers();
        java.util.logging.Handler julHandler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                julMessages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        ch.njol.skript.log.SkriptLogger.LOGGER.addHandler(julHandler);
        ch.njol.skript.log.SkriptLogger.LOGGER.setUseParentHandlers(false);
        try {
            serverField.set(null, server);
            capture.open();
            for (LogEntry entry : entries) {
                ch.njol.skript.log.SkriptLogger.log(entry);
            }

            assertEquals(3, handler.results.size());
            assertTrue(handler.results.stream().allMatch(
                    result -> result == LogHandler.LogResult.CACHED));
            for (LogEntry entry : entries) {
                assertEquals(0, countContaining(consoleMessages, entry.getMessage()),
                        "CACHED must not print initially: " + entry.getMessage());
                assertEquals(0, countContaining(julMessages, entry.getMessage()),
                        "CACHED must not emit a raw JUL record initially: " + entry.getMessage());
            }

            capture.close();
            Collection<LogEntry> retained = handler.getLog();
            ch.njol.skript.log.SkriptLogger.logAll(retained);

            assertEquals(3, retained.size());
            assertEquals(3, consoleMessages.size(), "one raw console record per entry");
            assertEquals(3, julMessages.size(), "one raw JUL record per tracked entry");
            for (LogEntry entry : entries) {
                assertEquals(1, countContaining(consoleMessages, entry.getMessage()),
                        "later logAll must print exactly once: " + entry.getMessage());
                assertEquals(1, countContaining(julMessages, entry.getMessage()),
                        "later logAll must emit one JUL record: " + entry.getMessage());
            }
            assertTrue(capture.retentionStatus().quiescent());
        } finally {
            try {
                clearCurrentThreadHandlers();
            } finally {
                try {
                    ch.njol.skript.log.SkriptLogger.LOGGER.removeHandler(julHandler);
                    ch.njol.skript.log.SkriptLogger.LOGGER.setUseParentHandlers(
                            originalUseParentHandlers);
                } finally {
                    serverField.set(null, originalServer);
                }
            }
        }
    }

    private static LogEntry rawEntry(Level level, String message) {
        return new RawLogEntry(level, message);
    }

    /** Avoids requiring a fully initialized Skript localization registry in this unit test. */
    private static final class RawLogEntry extends LogEntry {
        private RawLogEntry(Level level, String message) {
            super(level, ch.njol.skript.log.ErrorQuality.SEMANTIC_ERROR.quality(),
                    message, null, true);
        }

        @Override
        public String toFormattedString() {
            return getLevel().getName() + " " + getMessage();
        }
    }

    private static long countContaining(List<String> messages, String fragment) {
        return messages.stream().filter(message -> message.contains(fragment)).count();
    }

    private static Object matrixObjectMethod(
            Object proxy, java.lang.reflect.Method method, Object[] args, String name) {
        return switch (method.getName()) {
            case "toString" -> name;
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> throw new AssertionError("unexpected Object call: " + method);
        };
    }

    @Test
    void matrixAOpenBeforeRegistrationFailureShape() {
        OpenBeforeRegistrationHandler handler = new OpenBeforeRegistrationHandler();
        assertMatrixFailureCompletion(handler, handler.failure, true);
        assertEquals(1, handler.attempts);
        assertEquals(0, handler.openCalls, "delegate open threw before TrackingHandler.open");
    }

    @Test
    void matrixACloseAfterDeregistrationFailureShape() {
        AfterDeregistrationCloseHandler handler = new AfterDeregistrationCloseHandler();
        assertMatrixFailureCompletion(handler, handler.failure, false);
        assertEquals(1, handler.closeCalls);
    }

    @Test
    void matrixAOnStopFailureAfterDeregistrationShape() {
        OnStopFailureHandler handler = new OnStopFailureHandler();
        assertMatrixFailureCompletion(handler, handler.failure, false);
        assertEquals(1, handler.closeCalls);
    }

    private void assertMatrixFailureCompletion(
            TrackingHandler handler, RuntimeException expected, boolean failOnOpen) {
        access.useExactManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        AtomicInteger remaining = new AtomicInteger(-1);
        runOffMain(() -> {
            Throwable failure;
            if (failOnOpen) {
                failure = openFailure(access.managedCapture);
            } else {
                access.managedCapture.open();
                failure = closeFailure(access.managedCapture);
            }
            outcome.set(failure);
            remaining.set(identityCountOnCurrentThread(handler));
            access.loadFuture.completeExceptionally(failure);
        });
        runMainVerification(100);
        pumpMainSlices(2);

        assertAll(
                () -> assertSame(expected, outcome.get()),
                () -> assertEquals(0, remaining.get()),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        access.managedCapture.retentionStatus().state()),
                () -> assertTrue(access.managedCapture.retentionStatus().failures()
                        .contains(expected)),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isCompletedExceptionally()),
                () -> assertSame(expected, completionFailure(handle)),
                () -> assertEquals(1, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).retryCallbacks()),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls)
        );
    }

    @Test
    void matrixAPublicationTimeDiagnosticSurvivesSourceMutation() throws Exception {
        access.useManagedCapture = true;
        Config originalConfig = config(temp.resolve(SCRIPT));
        Config otherConfig = config(temp.resolve("scripts/other.sk"));
        Node originalNode = node(originalConfig, 6);
        LogEntry entry = new LogEntry(Level.SEVERE, "matrix-before-mutation", originalNode);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());

        runOffMain(() -> {
            access.managedCapture.open();
            access.managedHandler.log(entry);
            access.managedCapture.close();
            try {
                setField(entry, LogEntry.class, "level", Level.INFO);
                setField(entry, LogEntry.class, "message", "matrix-after-mutation");
                setField(originalNode, Node.class, "lineNum", 99);
                setField(originalNode, Node.class, "config", otherConfig);
            } catch (ReflectiveOperationException exception) {
                throw new AssertionError(exception);
            }
            access.loadFuture.complete(new ScriptInfo());
        });
        runMainVerification(100);

        ReloadReport report = handle.completion().getNow(null);
        assertAll(
                () -> assertEquals(Level.INFO, entry.getLevel()),
                () -> assertEquals("matrix-after-mutation", entry.getMessage()),
                () -> assertEquals(99, originalNode.getLine()),
                () -> assertSame(otherConfig, originalNode.getConfig()),
                () -> assertNotNull(report),
                () -> assertEquals(1, report.diagnostics().size()),
                () -> assertTrue(report.diagnostics().stream().anyMatch(diagnostic ->
                        SCRIPT.equals(diagnostic.path())
                                && Integer.valueOf(6).equals(diagnostic.line())
                                && "error".equals(diagnostic.severity())
                                && "matrix-before-mutation".equals(diagnostic.message()))),
                () -> assertTrue(report.diagnostics().stream().noneMatch(diagnostic ->
                        diagnostic.message().contains("after-mutation"))),
                () -> assertEquals(1, access.managedHandler.getNumErrors()),
                () -> assertEquals(1, access.managedHandler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(1, completions.get()),
                () -> assertSame(entry, access.loggedEntries.get(0),
                        "raw entries remain references; publication diagnostics are isolated")
        );

        Collection<LogEntry> copy = access.managedHandler.getLog();
        copy.clear();
        assertEquals(1, access.managedHandler.getLog().size());
        int openCalls = access.managedHandler.openCalls;
        assertThrows(IllegalStateException.class, () -> access.managedCapture.open());
        assertEquals(openCalls, access.managedHandler.openCalls);
        assertEquals(1, access.managedHandler.getLog().size());
        assertEquals(1, completions.get());
    }

    private static void setField(
            Object target, Class<?> owner, String name, Object value
    ) throws ReflectiveOperationException {
        java.lang.reflect.Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void matrixABoundedCopyCostAssessment() throws Exception {
        Path output = Path.of("build", "matrix-a-copy-measurement.txt");
        Files.createDirectories(output.getParent());
        for (int size : new int[]{128, 256, 512}) {
            ModernSkriptBridge.ConcurrentRetainingLogHandler handler =
                    new ModernSkriptBridge.ConcurrentRetainingLogHandler();
            int observedCopyReferences = 0;
            long elapsed = 0L;
            for (int index = 0; index < size; index++) {
                long logStarted = System.nanoTime();
                handler.log(new LogEntry(Level.INFO, "matrix-copy-" + size + "-" + index));
                elapsed += System.nanoTime() - logStarted;
                observedCopyReferences += snapshotReferenceVolume(handler);
            }
            int copiedReferences = size * (size + 1);
            String measurement = "java=" + System.getProperty("java.version")
                    + " n=" + size
                    + " elapsedNs=" + elapsed
                    + " copiedReferences=" + copiedReferences
                    + " observedCopyReferences=" + observedCopyReferences
                    + " elapsedNsPerCopiedReference="
                    + ((double) elapsed / copiedReferences)
                    + System.lineSeparator();
            Files.writeString(output, measurement,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            assertTrue(size <= 512, "bounded assessment only");
            assertTrue(elapsed > 0);
            assertEquals(size * (size + 1), copiedReferences,
                    "entries plus diagnostics copy-volume model: 2 * n(n+1)/2");
            assertEquals(copiedReferences, observedCopyReferences,
                    "actual post-publication snapshot reference volume");
            assertEquals(size, handler.getLog().size());
            assertEquals(0, handler.getNumErrors());
        }
    }

    private static int snapshotReferenceVolume(
            ModernSkriptBridge.ConcurrentRetainingLogHandler handler
    ) throws ReflectiveOperationException {
        java.lang.reflect.Field snapshotField =
                ModernSkriptBridge.ConcurrentRetainingLogHandler.class.getDeclaredField("snapshot");
        snapshotField.setAccessible(true);
        Object snapshot = snapshotField.get(handler);
        java.lang.reflect.Field entriesField = snapshot.getClass().getDeclaredField("entries");
        java.lang.reflect.Field diagnosticsField = snapshot.getClass().getDeclaredField("diagnostics");
        entriesField.setAccessible(true);
        diagnosticsField.setAccessible(true);
        return ((List<?>) entriesField.get(snapshot)).size()
                + ((List<?>) diagnosticsField.get(snapshot)).size();
    }

    @Test
    void matrixANoJoinOutcomeBeforeRejection() throws Exception {
        assertNoJoinVisibility(false);
    }

    @Test
    void matrixANoJoinRejectionBeforeOutcome() throws Exception {
        assertNoJoinVisibility(true);
    }

    private void assertNoJoinVisibility(boolean rejectionBeforeOutcome) throws Exception {
        RejectingScheduler rejecting = useRejectingScheduler(false);
        access.useManagedCapture = true;
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        int loadedBaseline = access.loadedScriptsCalls;
        String message = "matrix-no-join-" + rejectionBeforeOutcome;
        LogEntry outcome = new LogEntry(Level.SEVERE, message,
                node(config(temp.resolve(SCRIPT)), 44));
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch outcomeAction = new CountDownLatch(1);
        CountDownLatch outcomePublished = new CountDownLatch(1);
        CountDownLatch inspectRegistration = new CountDownLatch(1);
        CountDownLatch registrationInspected = new CountDownLatch(1);
        CountDownLatch closeAction = new CountDownLatch(1);
        CountDownLatch closePublished = new CountDownLatch(1);
        CountDownLatch completeAction = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger registrationDuringRetries = new AtomicInteger(-1);
        AtomicInteger registrationAfterClose = new AtomicInteger(-1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        List<String> order = new CopyOnWriteArrayList<>();
        String[] futureHbMarker = new String[1];
        Thread worker = new Thread(() -> {
            try {
                access.managedCapture.open();
                opened.countDown();
                awaitLatch(outcomeAction);
                access.managedHandler.log(outcome);
                order.add("outcome");
                outcomePublished.countDown();
                awaitLatch(inspectRegistration);
                registrationDuringRetries.set(identityCountOnCurrentThread(access.managedHandler));
                registrationInspected.countDown();
                awaitLatch(closeAction);
                access.managedCapture.close();
                registrationAfterClose.set(identityCountOnCurrentThread(access.managedHandler));
                futureHbMarker[0] = "future-hb-" + message;
                closePublished.countDown();
                awaitLatch(completeAction);
                access.loadFuture.complete(new ScriptInfo());
                awaitLatch(release);
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
                opened.countDown();
                outcomePublished.countDown();
                registrationInspected.countDown();
                closePublished.countDown();
            } finally {
                // Successful-path cleanup happens only after main releases the worker following
                // its assertions; there is no worker-finally removal before those assertions.
                clearCurrentThreadHandlers();
            }
        }, "matrix-a-no-join-worker");

        try (EscalationLog log = new EscalationLog()) {
            worker.start();
            try {
                awaitLatch(opened);
                if (rejectionBeforeOutcome) {
                    rejecting.rejecting(true);
                    scheduler.clock().setMillis(30_000);
                    scheduler.runDueTasks();
                    pumpMainSlices(3);
                    order.add("rejection");
                    rejecting.rejecting(false);
                    outcomeAction.countDown();
                    awaitLatch(outcomePublished);
                } else {
                    outcomeAction.countDown();
                    awaitLatch(outcomePublished);
                    rejecting.rejecting(true);
                    scheduler.clock().setMillis(30_000);
                    scheduler.runDueTasks();
                    pumpMainSlices(3);
                    order.add("rejection");
                    rejecting.rejecting(false);
                }

                assertEquals(4, rejecting.rejections.get());
                assertEquals(1, log.blockedCount());
                handle.cancel();
                inspectRegistration.countDown();
                awaitLatch(registrationInspected);
                assertEquals(1, registrationDuringRetries.get(),
                        "registration must remain present during main retries");
                assertNoJoinSideEffects(handle, loadedBaseline, completions);

                closeAction.countDown();
                awaitLatch(closePublished);
                assertEquals(0, registrationAfterClose.get());
                assertTrue(access.managedCapture.retentionStatus().quiescent());
                scheduler.runMainTasks();
                pumpMainSlices(2);
                assertFalse(access.loadFuture.isDone(),
                        "close publication alone must not complete the load future");
                assertNoJoinSideEffects(handle, loadedBaseline, completions);

                completeAction.countDown();
                awaitFutureDone(access.loadFuture);
                awaitPendingMainTask(scheduler);
                assertEquals("future-hb-" + message, futureHbMarker[0],
                        "future completion must publish the worker outcome through its HB");
                scheduler.runMainTasks();
                scheduler.advanceTime(100);
                scheduler.runDueTasks();
                scheduler.runMainTasks();

                ModernSkriptBridge.RetentionObservation callbacks = observation(handle);
                ReloadReport report = handle.completion().getNow(null);
                assertAll(
                        () -> assertNull(workerFailure.get()),
                        () -> assertEquals(rejectionBeforeOutcome
                                        ? List.of("rejection", "outcome")
                                        : List.of("outcome", "rejection"), order),
                        () -> assertEquals(1, completions.get()),
                        () -> assertTrue(handle.completion().isDone()),
                        () -> assertFalse(handle.completion().isCompletedExceptionally()),
                        () -> assertEquals(1, callbacks.terminationCallbacks()),
                        () -> assertEquals(0, callbacks.verificationCallbacks()),
                        () -> assertEquals(1, callbacks.finishCallbacks()),
                        () -> assertEquals(1, access.managedHandler.getLogCalls),
                        () -> assertEquals(1, access.logAllCalls),
                        () -> assertEquals(loadedBaseline + 1, access.loadedScriptsCalls),
                        () -> assertEquals(1, access.isAsyncCalls),
                        () -> assertEquals(0, access.managedStopCalls()),
                        () -> assertEquals(1, callbacks.escalationLogs()),
                        () -> assertEquals(1, log.blockedCount()),
                        () -> assertEquals(RetentionEscalationState.RECOVERED, callbacks.state()),
                        () -> assertNotNull(report),
                        () -> assertTrue(report != null && report.diagnostics().stream().anyMatch(diagnostic ->
                                SCRIPT.equals(diagnostic.path())
                                        && Integer.valueOf(44).equals(diagnostic.line())
                                        && "error".equals(diagnostic.severity())
                                        && message.equals(diagnostic.message()))),
                        () -> assertTrue(worker.isAlive(),
                                "worker must remain alive during main visibility assertions")
                );
            } finally {
                outcomeAction.countDown();
                inspectRegistration.countDown();
                closeAction.countDown();
                completeAction.countDown();
                release.countDown();
                rejecting.rejecting(false);
                joinWorker(worker);
                clearCurrentThreadHandlers();
            }
        }
    }

    private void assertNoJoinSideEffects(
            ReloadHandle handle, int loadedBaseline, AtomicInteger completions) {
        assertAll(
                () -> assertEquals(0, access.managedHandler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(loadedBaseline, access.loadedScriptsCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(0, completions.get()),
                () -> assertFalse(handle.completion().isDone())
        );
    }

    private static void awaitFutureDone(CompletableFuture<?> future) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!future.isDone()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("timed out waiting for future completion without join");
            }
            Thread.yield();
        }
    }

    private static void awaitPendingMainTask(FakeScheduler scheduler) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (scheduler.pendingMainTaskCount() == 0) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("timed out waiting for the termination main callback");
            }
            Thread.yield();
        }
    }

    /** Real Skript-shaped supplier futures plus allOf/thenApply final open/close pair. */
    private final class MatrixRun {
        private final MatrixMode mode;
        private final int workerCount;
        private final int generations = 2;
        private final MatrixHandler handler = new MatrixHandler();
        private final List<CompletableFuture<Void>> futures = new CopyOnWriteArrayList<>();
        private final List<Thread> workers = new CopyOnWriteArrayList<>();
        private final List<String> expectedMessages = new CopyOnWriteArrayList<>();
        private final List<String> expectedDiagnostics = new CopyOnWriteArrayList<>();
        private final CountDownLatch start = new CountDownLatch(1);
        private final CountDownLatch configsDone;
        private final CountDownLatch finalDone = new CountDownLatch(1);
        private final CountDownLatch inspectWorkers = new CountDownLatch(1);
        private final CountDownLatch workersInspected;
        private final CountDownLatch releaseWorkers = new CountDownLatch(1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final AtomicReference<String> finalThread = new AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicIntegerArray identities;
        private final java.util.concurrent.atomic.AtomicIntegerArray unrelatedIdentities;
        private ModernSkriptBridge.ManagedLogCapture capture;
        private ReloadHandle handle;
        private AtomicInteger completions;
        private LogHandler mainUnrelated;
        private String mainName;
        private int loadedBaseline;

        private MatrixRun(MatrixMode mode) {
            useRejectingScheduler(false);
            this.mode = mode;
            workerCount = mode == MatrixMode.INLINE_MAIN ? 2 : 3;
            configsDone = new CountDownLatch(workerCount);
            workersInspected = new CountDownLatch(workerCount);
            identities = new java.util.concurrent.atomic.AtomicIntegerArray(workerCount);
            unrelatedIdentities = new java.util.concurrent.atomic.AtomicIntegerArray(workerCount);
            access.useExactManagedCapture(handler);
            access.async = mode != MatrixMode.INLINE_MAIN;
        }

        private void run() throws Exception {
            mainName = Thread.currentThread().getName();
            access.loadScriptsHook = this::startLoad;
            handle = bridge.reload(request(100));
            completions = new AtomicInteger();
            handle.completion().whenComplete((ignored, throwable) -> completions.incrementAndGet());
            loadedBaseline = access.loadedScriptsCalls;
            try {
                if (mode != MatrixMode.INLINE_MAIN) {
                    start.countDown();
                    if (mode == MatrixMode.ASYNC_FINAL_MAIN) {
                        awaitLatch(configsDone);
                        mainUnrelated = unrelatedHandler();
                        mainUnrelated.open();
                        finalizer().run();
                    }
                    awaitLatch(finalDone);
                }
                runMainVerification(100);
                if (mode != MatrixMode.INLINE_MAIN) {
                    inspectWorkers.countDown();
                    awaitLatch(workersInspected);
                }
                assertResult();
            } finally {
                start.countDown();
                inspectWorkers.countDown();
                releaseWorkers.countDown();
                for (Thread worker : workers) joinWorker(worker);
                clearCurrentThreadHandlers();
            }
        }

        private void startLoad() {
            capture = access.managedCapture;
            if (mode == MatrixMode.INLINE_MAIN) {
                runInlineSuppliers();
                finalizer().run();
                return;
            }
            for (int index = 0; index < workerCount; index++) {
                futures.add(new CompletableFuture<>());
                int workerIndex = index;
                Thread worker = new Thread(() -> runWorker(workerIndex),
                        "matrix-a-worker-" + workerIndex);
                workers.add(worker);
                worker.start();
            }
            if (mode == MatrixMode.ASYNC_LAST_WORKER) finalizer().run();
        }

        private void runInlineSuppliers() {
            mainUnrelated = unrelatedHandler();
            mainUnrelated.open();
            for (int index = 0; index < workerCount; index++) {
                futures.add(new CompletableFuture<>());
                for (int generation = 0; generation < generations; generation++) {
                    openLogClose(index, generation);
                }
                futures.get(index).complete(null);
            }
        }

        private void runWorker(int index) {
            LogHandler unrelated = unrelatedHandler();
            try {
                awaitLatch(start);
                unrelated.open();
                for (int generation = 0; generation < generations; generation++) {
                    openLogClose(index, generation);
                    assertEquals(0, identityCountOnCurrentThread(handler));
                    assertEquals(1, identityCountOnCurrentThread(unrelated));
                }
                futures.get(index).complete(null);
                configsDone.countDown();
                awaitLatch(inspectWorkers);
                identities.set(index, identityCountOnCurrentThread(handler));
                unrelatedIdentities.set(index, identityCountOnCurrentThread(unrelated));
                workersInspected.countDown();
                awaitLatch(releaseWorkers);
            } catch (Throwable throwable) {
                failure.compareAndSet(null, throwable);
                configsDone.countDown();
                workersInspected.countDown();
                finalDone.countDown();
            } finally {
                clearCurrentThreadHandlers();
            }
        }

        private void openLogClose(int worker, int generation) {
            capture.open();
            logOne("scripts/matrix-" + worker + ".sk", 10 + worker * 10 + generation,
                    "matrix-" + worker + "-" + generation + "-warning", Level.WARNING, "warning");
            logOne("scripts/matrix-" + worker + ".sk", 10 + worker * 10 + generation,
                    "matrix-" + worker + "-" + generation + "-severe", Level.SEVERE, "error");
            logOne("scripts/matrix-" + worker + ".sk", 10 + worker * 10 + generation,
                    "matrix-" + worker + "-" + generation + "-info", Level.INFO, "info");
            capture.close();
        }

        private void logOne(String path, int line, String message, Level level, String severity) {
            try {
                Config config = config(temp.resolve(path));
                handler.log(new LogEntry(level, message, node(config, line)));
                expectedMessages.add(message);
                if (level.intValue() >= Level.WARNING.intValue()) {
                    expectedDiagnostics.add(path + ":" + line + ":" + severity + ":" + message);
                }
            } catch (Exception exception) {
                throw new AssertionError(exception);
            }
        }

        private Runnable finalizer() {
            return () -> CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]))
                    .thenApply(ignored -> {
                        finalThread.set(Thread.currentThread().getName());
                        try {
                            capture.open();
                            logOne("scripts/matrix-final.sk", 999,
                                    "matrix-final-warning", Level.WARNING, "warning");
                            logOne("scripts/matrix-final.sk", 999,
                                    "matrix-final-severe", Level.SEVERE, "error");
                            logOne("scripts/matrix-final.sk", 999,
                                    "matrix-final-info", Level.INFO, "info");
                            capture.close();
                            access.loadFuture.complete(new ScriptInfo());
                        } catch (Throwable throwable) {
                            failure.compareAndSet(null, throwable);
                            access.loadFuture.completeExceptionally(throwable);
                        } finally {
                            finalDone.countDown();
                        }
                        return null;
                    });
        }

        private void assertResult() {
            assertNull(failure.get());
            int packages = workerCount * generations + 1;
            ModernSkriptBridge.RetentionObservation callbacks = observation(handle);
            assertAll(
                    () -> assertEquals(packages, handler.openCalls),
                    () -> assertEquals(packages, handler.closeCalls),
                    () -> assertEquals(packages, handler.openThreads.size()),
                    () -> assertEquals(packages, handler.closeThreads.size()),
                    () -> assertEquals(1, callbacks.terminationCallbacks()),
                    () -> assertEquals(1, callbacks.verificationCallbacks()),
                    () -> assertEquals(1, callbacks.finishCallbacks()),
                    () -> assertEquals(0, callbacks.retryCallbacks()),
                    () -> assertEquals(0, callbacks.watchdogCallbacks()),
                    () -> assertEquals(1, completions.get()),
                    () -> assertTrue(handle.completion().isDone()),
                    () -> assertFalse(handle.completion().isCompletedExceptionally()),
                    () -> assertEquals(1, access.logAllCalls),
                    () -> assertEquals(1, access.isAsyncCalls),
                    () -> assertEquals(loadedBaseline + 1, access.loadedScriptsCalls),
                    () -> assertEquals(1, handler.getLogCalls),
                    () -> assertTrue(capture.retentionStatus().quiescent()),
                    () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                            capture.retentionStatus().state())
            );

            if (mode == MatrixMode.INLINE_MAIN) {
                assertTrue(handler.openThreads.stream().allMatch(mainName::equals));
                assertTrue(handler.closeThreads.stream().allMatch(mainName::equals));
                assertEquals(mainName, finalThread.get());
                assertEquals(0, identityCountOnCurrentThread(handler));
                assertTrue(handlersOnCurrentThread().contains(mainUnrelated));
            } else {
                for (Thread worker : workers) {
                    assertTrue(worker.isAlive(), "worker joined before main assertions");
                }
                for (int index = 0; index < workerCount; index++) {
                    assertEquals(0, identities.get(index));
                    assertEquals(1, unrelatedIdentities.get(index));
                }
                if (mode == MatrixMode.ASYNC_LAST_WORKER) {
                    assertTrue(finalThread.get().startsWith("matrix-a-worker-"));
                    assertTrue(handler.openThreads.stream().noneMatch(mainName::equals));
                    assertTrue(handler.closeThreads.stream().noneMatch(mainName::equals));
                } else {
                    assertEquals(mainName, finalThread.get());
                    assertEquals(1, handler.openThreads.stream().filter(mainName::equals).count());
                    assertEquals(1, handler.closeThreads.stream().filter(mainName::equals).count());
                    assertEquals(0, identityCountOnCurrentThread(handler));
                    assertTrue(handlersOnCurrentThread().contains(mainUnrelated));
                }
            }

            List<String> expectedSorted = expectedMessages.stream().sorted().toList();
            List<String> retainedSorted = handler.getLog().stream()
                    .map(LogEntry::getMessage).sorted().toList();
            assertEquals(expectedSorted, retainedSorted);
            assertEquals(packages, handler.getNumErrors());
            assertEquals(expectedMessages.size(), handler.results.size());
            assertTrue(handler.results.stream().allMatch(
                    result -> result == LogHandler.LogResult.CACHED));
            assertEquals(expectedSorted, access.loggedEntries.stream()
                    .map(LogEntry::getMessage).sorted().toList());

            ReloadReport report = handle.completion().getNow(null);
            assertNotNull(report);
            List<String> actualDiagnostics = report.diagnostics().stream()
                    .map(diagnostic -> diagnostic.path() + ":" + diagnostic.line() + ":"
                            + diagnostic.severity() + ":" + diagnostic.message())
                    .sorted().toList();
            assertEquals(expectedDiagnostics.stream().sorted().toList(), actualDiagnostics);
            assertEquals(packages, report.diagnostics().stream()
                    .filter(diagnostic -> diagnostic.severity().equals("error")).count());
            assertEquals(packages, report.diagnostics().stream()
                    .filter(diagnostic -> diagnostic.severity().equals("warning")).count());
            assertTrue(report.diagnostics().stream()
                    .noneMatch(diagnostic -> diagnostic.message().endsWith("-info")));

            Collection<LogEntry> copy = handler.getLog();
            int retainedSize = copy.size();
            copy.clear();
            assertEquals(retainedSize, handler.getLog().size(), "returned copy must be isolated");
            int openCallsBeforeLateOpen = handler.openCalls;
            assertThrows(IllegalStateException.class, () -> capture.open());
            assertEquals(openCallsBeforeLateOpen, handler.openCalls);
            assertEquals(retainedSize, handler.getLog().size(), "seal must prevent late mutation");
            assertEquals(1, access.logAllCalls);
            assertEquals(1, completions.get());
        }
    }

    @Test
    void matrixBManagedCooperativeCancelCannotOvertakeRecordedExceptionalTermination()
            throws Exception {
        BlockingSubmissionScheduler blocking = useBlockingSubmissionScheduler();
        TrackingHandler handler = new TrackingHandler();
        useMonitoredManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(5_000));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch terminate = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        RuntimeException termination =
                new IllegalStateException("matrix-b-recorded-termination");
        Thread worker = new Thread(() -> {
            try {
                access.managedCapture.open();
                opened.countDown();
                awaitLatch(terminate);
                access.managedCapture.close();
                access.loadFuture.completeExceptionally(termination);
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
                opened.countDown();
            } finally {
                clearCurrentThreadHandlers();
            }
        }, "matrix-b-managed-termination-order");

        ReloadReport reportBeforeRelease;
        try {
            worker.start();
            awaitLatch(opened);
            runOffMain(handle::cancel);
            assertAll(
                    () -> assertFalse(handle.completion().isDone(),
                            "off-main cancel completed while the real supplier was alive"),
                    () -> assertFalse(access.managedCapture.retentionStatus().quiescent()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, access.managedStopCalls()),
                    () -> assertEquals(0, completions.get())
            );

            terminate.countDown();
            awaitLatch(blocking.submissionEntered);
            // Actual termination is recorded and retention is closed, but its termination
            // callback is still blocked before enqueue. A repeated cooperative cancel may
            // enqueue finish first; ensureTerminationProcessedOnMain must preserve the failure.
            runOffMain(handle::cancel);
            scheduler.runMainTasks();
            reportBeforeRelease = handle.completion().getNow(null);
            assertNotNull(reportBeforeRelease,
                    "authorized finish did not apply already-recorded termination on main");
            assertEquals(0, observation(handle).terminationCallbacks(),
                    "the blocked termination callback ran before its submission was released");
        } finally {
            terminate.countDown();
            blocking.releaseSubmission.countDown();
            joinWorker(worker);
        }
        if (workerFailure.get() != null) throw new AssertionError(workerFailure.get());

        scheduler.runMainTasks();
        ReloadReport report = handle.completion().getNow(null);
        runOffMain(handle::cancel);
        handle.cancel();
        scheduler.runMainTasks();
        scheduler.advanceTime(5_000);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        scheduler.advanceTime(ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS);
        scheduler.runDueTasks();
        scheduler.runMainTasks();

        assertAll(
                () -> assertSame(reportBeforeRelease, report),
                () -> assertSame(report, handle.completion().getNow(null)),
                () -> assertNotNull(report),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertTrue(report != null && report.diagnostics().stream().anyMatch(
                        diagnostic -> "error".equals(diagnostic.severity())
                                && diagnostic.message().contains(
                                        "IllegalStateException: matrix-b-recorded-termination"))),
                () -> assertEquals(1, completions.get()),
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(0, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).retryCallbacks()),
                () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                () -> assertFalse(observation(handle).rejectionRecorded()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    @Test
    void matrixBManagedShutdownDuringSupplierCloseRejectsOffMainWithoutFallback()
            throws Exception {
        RejectingScheduler rejecting = useRejectingScheduler(false);
        CountDownLatch closeEntered = new CountDownLatch(1);
        CountDownLatch releaseClose = new CountDownLatch(1);
        RuntimeException closeFailure =
                new IllegalStateException("matrix-b-close-after-deregistration");
        TrackingHandler handler = new TrackingHandler() {
            @Override
            public void close() {
                super.close();
                closeEntered.countDown();
                awaitLatch(releaseClose);
                throw closeFailure;
            }
        };
        useMonitoredManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(5_000));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch startClose = new CountDownLatch(1);
        AtomicReference<Throwable> closeOutcome = new AtomicReference<>();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                access.managedCapture.open();
                opened.countDown();
                awaitLatch(startClose);
                closeOutcome.set(closeFailure(access.managedCapture));
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
                opened.countDown();
            } finally {
                clearCurrentThreadHandlers();
            }
        }, "matrix-b-managed-supplier-close");
        RuntimeException termination =
                new IllegalStateException("matrix-b-shutdown-termination");
        Thread terminationWorker = new Thread(
                () -> access.loadFuture.completeExceptionally(termination),
                "matrix-b-managed-shutdown-termination");

        try {
            worker.start();
            awaitLatch(opened);
            startClose.countDown();
            awaitLatch(closeEntered);
            // The delegate has deregistered but has not returned/thrown publication yet.
            // Main close must not inspect the worker ThreadLocal or stop managed retention.
            handle.cancel();
            rejecting.rejecting(true);
            terminationWorker.start();
            joinWorker(terminationWorker);

            assertAll(
                    () -> assertEquals(1, rejecting.rejections.get()),
                    () -> assertTrue(observation(handle).rejectionRecorded()),
                    () -> assertFalse(access.managedCapture.retentionStatus().quiescent(),
                            "close outcome was published before the delegate returned"),
                    () -> assertFalse(handle.completion().isDone(),
                            "managed off-main rejection used the legacy terminal fallback"),
                    () -> assertEquals(0, observation(handle).terminationCallbacks()),
                    () -> assertEquals(0, observation(handle).finishCallbacks()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, access.managedStopCalls()),
                    () -> assertEquals(0, completions.get())
            );

            releaseClose.countDown();
            joinWorker(worker);
            if (workerFailure.get() != null) throw new AssertionError(workerFailure.get());
            assertSame(closeFailure, closeOutcome.get());
            assertTrue(access.managedCapture.retentionStatus().quiescent());

            handle.cancel();
            handle.cancel();
            Throwable terminal = completionFailure(handle);
            assertAll(
                    () -> assertSame(closeFailure, terminal),
                    () -> assertTrue(terminal != null
                            && List.of(terminal.getSuppressed()).contains(termination),
                            "recorded termination failure was not preserved"),
                    () -> assertTrue(terminal != null && List.of(terminal.getSuppressed())
                            .stream().anyMatch(failure -> failure.getMessage() != null
                                    && failure.getMessage().contains("scheduler rejected task")),
                            "scheduling rejection was not preserved"),
                    () -> assertEquals(1, completions.get()),
                    () -> assertTrue(handle.completion().isCompletedExceptionally()),
                    () -> assertEquals(1, observation(handle).terminationCallbacks()),
                    () -> assertEquals(0, observation(handle).verificationCallbacks()),
                    () -> assertEquals(1, observation(handle).finishCallbacks()),
                    () -> assertEquals(0, observation(handle).retryCallbacks()),
                    () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(0, observation(handle).escalationLogs()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, access.managedStopCalls()),
                    () -> assertEquals(0, scheduler.pendingTaskCount())
            );
        } finally {
            releaseClose.countDown();
            rejecting.rejecting(false);
            joinWorker(worker);
            joinWorker(terminationWorker);
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void matrixBQueueThenThrowManagedTerminationRunsAcceptedCallbackOnce() {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        TrackingHandler handler = new TrackingHandler();
        useMonitoredManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(5_000));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        handle.cancel();
        queueing.armMain();
        completeRealManagedLoadOnWorker();

        assertAll(
                () -> assertEquals(1, queueing.mainRejections),
                () -> assertEquals(0, queueing.laterRejections),
                () -> assertEquals(0, observation(handle).terminationCallbacks()),
                () -> assertEquals(0, observation(handle).finishCallbacks()),
                () -> assertFalse(observation(handle).rejectionRecorded()),
                () -> assertFalse(handle.completion().isDone()),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, completions.get())
        );

        scheduler.runMainTasks();
        scheduler.runMainTasks();
        assertAll(
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(0, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(1, queueing.mainRejections),
                () -> assertFalse(observation(handle).rejectionRecorded()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    @Test
    void matrixBQueueThenThrowManagedVerificationRunsAcceptedCallbackOnce() {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        TrackingHandler handler = new TrackingHandler();
        useMonitoredManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        completeRealManagedLoadOnWorker();
        queueing.armLater();
        scheduler.runMainTasks();

        assertAll(
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(0, observation(handle).verificationCallbacks()),
                () -> assertEquals(0, observation(handle).finishCallbacks()),
                () -> assertEquals(0, queueing.mainRejections),
                () -> assertEquals(1, queueing.laterRejections),
                () -> assertFalse(observation(handle).rejectionRecorded()),
                () -> assertFalse(handle.completion().isDone()),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, completions.get())
        );

        scheduler.advanceTime(100);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        scheduler.runMainTasks();
        assertAll(
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(1, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(1, queueing.laterRejections),
                () -> assertFalse(observation(handle).rejectionRecorded()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    @Test
    void matrixBQueueThenThrowManagedFinishRunsAcceptedCallbackOnce() {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        TrackingHandler handler = new TrackingHandler();
        useMonitoredManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(5_000));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        completeRealManagedLoadOnWorker();
        scheduler.runMainTasks();
        assertEquals(1, observation(handle).terminationCallbacks());
        assertEquals(0, observation(handle).finishCallbacks());

        queueing.armMain();
        runOffMain(handle::cancel);
        assertAll(
                () -> assertEquals(1, queueing.mainRejections),
                () -> assertEquals(0, queueing.laterRejections),
                () -> assertEquals(0, observation(handle).verificationCallbacks()),
                () -> assertEquals(0, observation(handle).finishCallbacks()),
                () -> assertFalse(observation(handle).rejectionRecorded()),
                () -> assertFalse(handle.completion().isDone()),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, completions.get())
        );

        scheduler.runMainTasks();
        scheduler.runMainTasks();
        assertAll(
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(0, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(1, queueing.mainRejections),
                () -> assertFalse(observation(handle).rejectionRecorded()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    @Test
    void matrixBManagedShutdownFencesAcceptedVerificationCallback() {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        TrackingHandler handler = new TrackingHandler();
        useMonitoredManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(5_000));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        completeRealManagedLoadOnWorker();
        queueing.armLater();
        scheduler.runMainTasks();

        assertAll(
                () -> assertEquals(1, queueing.laterRejections),
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(0, observation(handle).verificationCallbacks()),
                () -> assertEquals(0, observation(handle).finishCallbacks()),
                () -> assertFalse(handle.completion().isDone())
        );

        handle.cancel();
        handle.cancel();
        assertAll(
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(1, completions.get())
        );

        scheduler.advanceTime(5_000);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        scheduler.advanceTime(ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        assertAll(
                () -> assertEquals(2, observation(handle).terminationCallbacks(),
                        "main close rechecks recorded termination once; stale verification adds none"),
                () -> assertEquals(1, observation(handle).verificationCallbacks(),
                        "the accepted stale callback may be observed, but must fence report access"),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).retryCallbacks()),
                () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                () -> assertEquals(0, queueing.mainRejections),
                () -> assertEquals(1, queueing.laterRejections),
                () -> assertFalse(observation(handle).rejectionRecorded()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(1, completions.get()),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    @Test
    void matrixBManagedShutdownFencesAcceptedRetryCallback() throws Exception {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        OpenFailureHandler handler = new OpenFailureHandler();
        handler.failClose = true;
        useMonitoredManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        CountDownLatch openResolved = new CountDownLatch(1);
        CountDownLatch terminationSubmitted = new CountDownLatch(1);
        CountDownLatch recover = new CountDownLatch(1);
        AtomicReference<Throwable> openOutcome = new AtomicReference<>();
        AtomicReference<Throwable> closeOutcome = new AtomicReference<>();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                Throwable open = openFailure(access.managedCapture);
                openOutcome.set(open);
                openResolved.countDown();
                access.loadFuture.completeExceptionally(open);
                terminationSubmitted.countDown();
                awaitLatch(recover);
                closeOutcome.set(closeFailure(access.managedCapture));
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
                openResolved.countDown();
                terminationSubmitted.countDown();
            } finally {
                clearCurrentThreadHandlers();
            }
        }, "matrix-b-managed-retry-recovery");

        try {
            worker.start();
            awaitLatch(openResolved);
            awaitLatch(terminationSubmitted);
            scheduler.runMainTasks();
            queueing.armLater();
            scheduler.advanceTime(100);
            scheduler.runDueTasks();
            scheduler.runMainTasks();

            assertAll(
                    () -> assertNotNull(openOutcome.get()),
                    () -> assertFalse(access.managedCapture.retentionStatus().quiescent()),
                    () -> assertEquals(1, observation(handle).terminationCallbacks()),
                    () -> assertEquals(1, observation(handle).verificationCallbacks()),
                    () -> assertEquals(1, observation(handle).finishCallbacks()),
                    () -> assertEquals(0, observation(handle).retryCallbacks()),
                    () -> assertEquals(1, observation(handle).retentionRetries()),
                    () -> assertEquals(1, queueing.laterRejections),
                    () -> assertFalse(observation(handle).rejectionRecorded()),
                    () -> assertFalse(handle.completion().isDone()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, completions.get())
            );

            handle.cancel();
            assertAll(
                    () -> assertEquals(2, observation(handle).terminationCallbacks()),
                    () -> assertEquals(2, observation(handle).finishCallbacks()),
                    () -> assertFalse(handle.completion().isDone()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, access.managedStopCalls())
            );

            handler.failClose = false;
            recover.countDown();
            joinWorker(worker);
            if (workerFailure.get() != null) throw new AssertionError(workerFailure.get());
            assertNotNull(closeOutcome.get());
            assertTrue(access.managedCapture.retentionStatus().quiescent());

            // Recovery is confirmed before the accepted retry is due. Repeated main close
            // performs the one authorized terminal path; the accepted retry then becomes stale.
            handle.cancel();
            handle.cancel();
            Throwable terminal = completionFailure(handle);
            assertAll(
                    () -> assertSame(openOutcome.get(), terminal),
                    () -> assertTrue(access.managedCapture.retentionStatus().failures()
                            .contains(closeOutcome.get())),
                    () -> assertEquals(3, observation(handle).finishCallbacks()),
                    () -> assertEquals(0, observation(handle).retryCallbacks()),
                    () -> assertEquals(1, completions.get()),
                    () -> assertTrue(handle.completion().isCompletedExceptionally()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, access.managedStopCalls())
            );

            scheduler.advanceTime(10);
            scheduler.runDueTasks();
            scheduler.runMainTasks();
            scheduler.advanceTime(ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS);
            scheduler.runDueTasks();
            scheduler.runMainTasks();
            assertAll(
                    () -> assertEquals(3, observation(handle).terminationCallbacks(),
                            "two main-close rechecks precede the stale retry; retry adds none"),
                    () -> assertEquals(1, observation(handle).verificationCallbacks()),
                    () -> assertEquals(3, observation(handle).finishCallbacks()),
                    () -> assertEquals(1, observation(handle).retryCallbacks(),
                            "stale accepted retry may be observed but cannot repeat completion"),
                    () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(1, observation(handle).retentionRetries()),
                    () -> assertEquals(0, observation(handle).escalationLogs()),
                    () -> assertEquals(0, queueing.mainRejections),
                    () -> assertEquals(1, queueing.laterRejections),
                    () -> assertFalse(observation(handle).rejectionRecorded()),
                    () -> assertEquals(1, completions.get()),
                    () -> assertSame(terminal, completionFailure(handle)),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, access.managedStopCalls()),
                    () -> assertEquals(0, scheduler.pendingTaskCount())
            );
        } finally {
            handler.failClose = false;
            recover.countDown();
            joinWorker(worker);
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void matrixBManagedShutdownFencesAcceptedWatchdogCallback() throws Exception {
        QueueThenThrowScheduler queueing = useQueueThenThrowScheduler();
        TrackingHandler handler = new TrackingHandler();
        useMonitoredManagedCapture(handler);
        queueing.armLater();
        ReloadHandle handle = bridge.reload(request(120_000));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch finishWork = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                access.managedCapture.open();
                opened.countDown();
                awaitLatch(finishWork);
                access.managedCapture.close();
                access.loadFuture.complete(new ScriptInfo());
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
                opened.countDown();
            } finally {
                clearCurrentThreadHandlers();
            }
        }, "matrix-b-managed-watchdog-shutdown");

        try {
            worker.start();
            awaitLatch(opened);
            handle.cancel();
            assertAll(
                    () -> assertEquals(1, queueing.laterRejections),
                    () -> assertEquals(0, observation(handle).terminationCallbacks()),
                    () -> assertEquals(0, observation(handle).finishCallbacks()),
                    () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                    () -> assertFalse(access.managedCapture.retentionStatus().quiescent()),
                    () -> assertFalse(handle.completion().isDone()),
                    () -> assertEquals(0, handler.getLogCalls),
                    () -> assertEquals(0, access.logAllCalls),
                    () -> assertEquals(0, access.isAsyncCalls),
                    () -> assertEquals(0, access.managedStopCalls()),
                    () -> assertEquals(0, completions.get())
            );

            finishWork.countDown();
            joinWorker(worker);
            if (workerFailure.get() != null) throw new AssertionError(workerFailure.get());
            scheduler.runMainTasks();
            handle.cancel();
            handle.cancel();
            assertAll(
                    () -> assertNotNull(handle.completion().getNow(null)),
                    () -> assertFalse(handle.completion().isCompletedExceptionally()),
                    () -> assertEquals(1, observation(handle).terminationCallbacks()),
                    () -> assertEquals(0, observation(handle).verificationCallbacks()),
                    () -> assertEquals(1, observation(handle).finishCallbacks()),
                    () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                    () -> assertEquals(1, handler.getLogCalls),
                    () -> assertEquals(1, access.logAllCalls),
                    () -> assertEquals(1, access.isAsyncCalls),
                    () -> assertEquals(0, access.managedStopCalls()),
                    () -> assertEquals(1, completions.get())
            );

            scheduler.advanceTime(ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS);
            scheduler.runDueTasks();
            scheduler.runMainTasks();
            assertAll(
                    () -> assertEquals(1, observation(handle).watchdogCallbacks(),
                            "stale accepted watchdog may be observed but cannot restart monitoring"),
                    () -> assertEquals(0, observation(handle).retryCallbacks()),
                    () -> assertEquals(1, observation(handle).finishCallbacks()),
                    () -> assertEquals(0, queueing.mainRejections),
                    () -> assertEquals(1, queueing.laterRejections),
                    () -> assertFalse(observation(handle).rejectionRecorded()),
                    () -> assertEquals(1, handler.getLogCalls),
                    () -> assertEquals(1, access.logAllCalls),
                    () -> assertEquals(1, access.isAsyncCalls),
                    () -> assertEquals(0, access.managedStopCalls()),
                    () -> assertEquals(1, completions.get()),
                    () -> assertEquals(0, scheduler.pendingTaskCount())
            );
        } finally {
            finishWork.countDown();
            joinWorker(worker);
            clearCurrentThreadHandlers();
        }
    }

    @Test
    void matrixBRootNullImmediateHandleSkipsVerificationDeferred() {
        // DEFERRED FINDING for the final controller ruling: root-null currently returns an
        // immediately completed handle and skips verification. Matrix-B characterizes that
        // behavior only; this test must not be read as approval or as a production change.
        bridge = new ModernSkriptBridge(null, null, scheduler, access);
        ReloadHandle handle = bridge.reload(request(5_000));
        ReloadReport report = handle.completion().getNow(null);

        assertNotNull(report);
        handle.cancel();
        assertAll(
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertSame(report, handle.completion().getNow(null)),
                () -> assertFalse(report.reloaded()),
                () -> assertFalse(report.fullReload()),
                () -> assertTrue(report.diagnostics().isEmpty()),
                () -> assertTrue(report.loadedAfter().isEmpty()),
                () -> assertTrue(report.structured()),
                () -> assertEquals(0, access.startCalls),
                () -> assertEquals(0, access.loadCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    @Test
    void matrixBManagedEmptyNoFilesKeepsVerificationDelay() {
        assertManagedNoFilesKeepVerification(new ReloadRequest(
                List.of(), List.of(), List.of(), false, 250));
    }

    @Test
    void matrixBManagedMissingFileNoAttemptKeepsVerificationDelay() {
        String missing = "scripts/missing.sk";
        assertManagedNoFilesKeepVerification(new ReloadRequest(
                List.of(missing), List.of(), List.of(missing), false, 250));
    }

    private void assertManagedNoFilesKeepVerification(ReloadRequest request) {
        TrackingHandler handler = new TrackingHandler();
        useMonitoredManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request);
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());

        assertAll(
                () -> assertEquals(0, access.loadCalls),
                () -> assertEquals(0, handler.openCalls),
                () -> assertEquals(0, handler.closeCalls),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent(),
                        "initial zero must be quiescent, not active registration"),
                () -> assertEquals(ModernSkriptBridge.RegistrationState.CONFIRMED_EMPTY,
                        access.managedCapture.retentionStatus().state()),
                () -> assertEquals(RetentionEscalationState.MONITORING,
                        observation(handle).state()),
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(0, observation(handle).verificationCallbacks()),
                () -> assertEquals(0, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).retryCallbacks()),
                () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                () -> assertFalse(handle.completion().isDone()),
                () -> assertEquals(0, completions.get())
        );

        scheduler.runMainTasks();
        scheduler.advanceTime(249);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        assertAll(
                () -> assertFalse(handle.completion().isDone(),
                        "no-files load skipped its verification window"),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, completions.get())
        );

        scheduler.advanceTime(1);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        ReloadReport report = handle.completion().getNow(null);
        assertAll(
                () -> assertNotNull(report),
                () -> assertFalse(report.reloaded()),
                () -> assertTrue(report.diagnostics().isEmpty()),
                () -> assertTrue(report.loadedAfter().isEmpty()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(1, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).retryCallbacks()),
                () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(1, completions.get()),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );

        scheduler.advanceTime(ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        assertAll(
                () -> assertEquals(1, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(1, completions.get()),
                () -> assertSame(report, handle.completion().getNow(null)),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    @Test
    void matrixBManagedImmediateSuccessBeforeWatchdogArming() {
        assertImmediateManagedFuture(true, false);
    }

    @Test
    void matrixBManagedImmediateExceptionBeforeWatchdogArming() {
        assertImmediateManagedFuture(true, true);
    }

    @Test
    void matrixBManagedImmediateSuccessAfterWatchdogArming() {
        assertImmediateManagedFuture(false, false);
    }

    @Test
    void matrixBManagedImmediateExceptionAfterWatchdogArming() {
        assertImmediateManagedFuture(false, true);
    }

    private void assertImmediateManagedFuture(boolean completeBeforeArming, boolean exceptional) {
        TrackingHandler handler = new TrackingHandler();
        useMonitoredManagedCapture(handler);
        RuntimeException termination =
                new IllegalStateException("matrix-b-immediate-" + exceptional);
        if (completeBeforeArming) {
            // The future is already complete before reload arms monitoring and delegates load.
            if (exceptional) access.loadFuture.completeExceptionally(termination);
            else access.loadFuture.complete(new ScriptInfo());
        } else if (exceptional) {
            // FakeAccess invokes this hook inside loadScripts, after watchdog arming.
            access.loadScriptsHook = () -> access.loadFuture.completeExceptionally(termination);
        } else {
            access.completeInline = true;
        }

        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        assertAll(
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(0, observation(handle).verificationCallbacks()),
                () -> assertEquals(0, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                () -> assertTrue(access.managedCapture.retentionStatus().quiescent()),
                () -> assertFalse(handle.completion().isDone(),
                        "immediate future completed before verification"),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, completions.get())
        );

        scheduler.runMainTasks();
        scheduler.advanceTime(99);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        assertAll(
                () -> assertFalse(handle.completion().isDone()),
                () -> assertEquals(0, observation(handle).finishCallbacks()),
                () -> assertEquals(0, handler.getLogCalls),
                () -> assertEquals(0, access.logAllCalls),
                () -> assertEquals(0, access.isAsyncCalls),
                () -> assertEquals(0, completions.get())
        );

        scheduler.advanceTime(1);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        ReloadReport report = handle.completion().getNow(null);
        assertAll(
                () -> assertNotNull(report),
                () -> assertEquals(!exceptional, report.reloaded()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(1, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).retryCallbacks()),
                () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                () -> assertFalse(observation(handle).rejectionRecorded()),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(1, completions.get()),
                () -> assertEquals(0, scheduler.pendingTaskCount()),
                () -> {
                    if (exceptional) {
                        assertTrue(report != null && report.diagnostics().stream().anyMatch(
                                diagnostic -> "error".equals(diagnostic.severity())
                                        && diagnostic.message().contains(
                                                "IllegalStateException: matrix-b-immediate-true")));
                    } else {
                        assertTrue(report != null && report.diagnostics().isEmpty());
                    }
                }
        );

        scheduler.advanceTime(ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
        assertAll(
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(1, observation(handle).verificationCallbacks()),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).retryCallbacks()),
                () -> assertEquals(0, observation(handle).watchdogCallbacks(),
                        "terminal seal must cancel immediate-load monitoring"),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(1, completions.get()),
                () -> assertSame(report, handle.completion().getNow(null)),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    @Test
    void matrixBManagedBeforeEnqueueMainRejectionRunsVerificationInline() {
        RejectingScheduler rejecting = useRejectingScheduler(false);
        TrackingHandler handler = new TrackingHandler();
        useMonitoredManagedCapture(handler);
        ReloadHandle handle = bridge.reload(request(100));
        AtomicInteger completions = new AtomicInteger();
        handle.completion().whenComplete((ignored, failure) -> completions.incrementAndGet());
        completeRealManagedLoadOnWorker();
        rejecting.rejecting(true);

        scheduler.runMainTasks();
        scheduler.runMainTasks();
        assertAll(
                () -> assertEquals(1, rejecting.rejections.get()),
                () -> assertEquals(1, observation(handle).terminationCallbacks()),
                () -> assertEquals(1, observation(handle).verificationCallbacks(),
                        "before-enqueue main rejection must preserve inline verification"),
                () -> assertEquals(1, observation(handle).finishCallbacks()),
                () -> assertEquals(0, observation(handle).retryCallbacks()),
                () -> assertEquals(0, observation(handle).watchdogCallbacks()),
                () -> assertFalse(observation(handle).rejectionRecorded(),
                        "main-inline rejection is not an off-main recorded rejection"),
                () -> assertEquals(1, handler.getLogCalls),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertEquals(1, access.isAsyncCalls),
                () -> assertEquals(0, access.managedStopCalls()),
                () -> assertEquals(1, completions.get()),
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(0, scheduler.pendingTaskCount())
        );
    }

    private void useMonitoredManagedCapture(TrackingHandler handler) {
        access.useManagedCapture = true;
        access.exactManagedCapture = false;
        access.managedHandler = handler;
    }

    private static ModernSkriptBridge.RetentionObservation observation(ReloadHandle handle) {
        return ((ModernSkriptBridge.ModernReloadHandle) handle).observation();
    }

    private static Throwable completionFailure(ReloadHandle handle) {
        if (!handle.completion().isDone()) return null;
        try {
            handle.completion().join();
            return null;
        } catch (CompletionException exception) {
            return exception.getCause();
        }
    }

    private static final class EscalationLog implements AutoCloseable {
        private final java.util.logging.Logger logger =
                java.util.logging.Logger.getLogger(ModernSkriptBridge.class.getName());
        private final List<String> messages = new CopyOnWriteArrayList<>();
        private final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        private EscalationLog() {
            logger.addHandler(handler);
        }

        private long blockedCount() {
            return messages.stream().filter(message -> message.contains("BLOCKED/UNKNOWN")).count();
        }

        @Override
        public void close() {
            logger.removeHandler(handler);
        }
    }

    private void assertLegacyProxyCompatibility(boolean dualInterface) {
        AtomicInteger getLogCalls = new AtomicInteger();
        AtomicInteger stopCalls = new AtomicInteger();
        AtomicInteger openCalls = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        List<Boolean> mainFlags = new CopyOnWriteArrayList<>();
        Class<?>[] interfaces = dualInterface
                ? new Class<?>[]{ModernSkriptBridge.LogCapture.class, OpenCloseable.class}
                : new Class<?>[]{ModernSkriptBridge.LogCapture.class};
        Object proxy = Proxy.newProxyInstance(
                ModernSkriptBridge.class.getClassLoader(), interfaces,
                (instance, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> "LegacyCaptureProxy";
                            case "hashCode" -> System.identityHashCode(instance);
                            case "equals" -> instance == args[0];
                            default -> null;
                        };
                    }
                    mainFlags.add(scheduler.isMainThread());
                    return switch (method.getName()) {
                        case "getLog" -> {
                            getLogCalls.incrementAndGet();
                            yield List.of();
                        }
                        case "stop" -> {
                            stopCalls.incrementAndGet();
                            yield null;
                        }
                        case "open" -> {
                            openCalls.incrementAndGet();
                            yield null;
                        }
                        case "close" -> {
                            closeCalls.incrementAndGet();
                            yield null;
                        }
                        default -> throw new AssertionError(
                                "unexpected legacy proxy call: " + method);
                    };
                });
        access.captureOverride = (ModernSkriptBridge.LogCapture) proxy;

        ReloadHandle handle = bridge.reload(request(100));
        assertSame(OpenCloseable.EMPTY, access.lastCloseable,
                "non-real proxies must not take the production OpenCloseable path");
        completeLoadOnWorker();
        scheduler.runMainTasks();
        scheduler.advanceTime(100);
        scheduler.runDueTasks();
        scheduler.runMainTasks();

        assertAll(
                () -> assertTrue(handle.completion().isDone()),
                () -> assertFalse(handle.completion().isCompletedExceptionally()),
                () -> assertEquals(1, getLogCalls.get()),
                () -> assertEquals(1, stopCalls.get(),
                        "legacy proxy retention is stopped on main"),
                () -> assertEquals(0, openCalls.get(),
                        "bridge must not drive a non-real proxy open()"),
                () -> assertEquals(0, closeCalls.get(),
                        "bridge must not drive a non-real proxy close()"),
                () -> assertEquals(1, access.logAllCalls),
                () -> assertTrue(mainFlags.stream().allMatch(Boolean::booleanValue),
                        "legacy proxy calls must remain on main")
        );
    }

    private ReloadRequest request(long verifyWindowMs) {
        return new ReloadRequest(
                List.of(SCRIPT), List.of(), List.of(SCRIPT), false, verifyWindowMs);
    }

    @Test
    void runnerOnMainRejectionRunsCompletionTaskDirectly() {
        useRejectingScheduler(true);
        AtomicInteger calls = new AtomicInteger();
        try {
            invokeRunnerSchedule(calls::incrementAndGet, true);
        } catch (RuntimeException rejection) {
            throw new AssertionError("runner did not run its main completion task", rejection);
        }
        assertEquals(1, calls.get());
    }

    @Test
    void runnerOffMainRejectionIsRethrownWithoutRunningCompletionTask() {
        useRejectingScheduler(true);
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Throwable> rejection = new AtomicReference<>();
        runOffMain(() -> {
            try {
                invokeRunnerSchedule(calls::incrementAndGet, true);
            } catch (RuntimeException exception) {
                rejection.set(exception);
            }
        });
        assertAll(
                () -> assertTrue(rejection.get() instanceof IllegalStateException),
                () -> assertEquals(0, calls.get())
        );
    }

    private void invokeRunnerSchedule(Runnable task, boolean modern) {
        try {
            java.lang.reflect.Method method = SyncJobRunner.class.getDeclaredMethod(
                    "scheduleCompletion",
                    PluginScheduler.class,
                    Runnable.class,
                    boolean.class,
                    long.class);
            method.setAccessible(true);
            method.invoke(null, scheduler, task, modern, 0L);
        } catch (InvocationTargetException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new AssertionError(cause);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private RejectingScheduler useRejectingScheduler(boolean rejecting) {
        RejectingScheduler rejectingScheduler = new RejectingScheduler();
        rejectingScheduler.rejecting(rejecting);
        scheduler = rejectingScheduler;
        access = new FakeAccess(scheduler);
        bridge = new ModernSkriptBridge(null, temp, scheduler, access);
        return rejectingScheduler;
    }

    private QueueThenThrowScheduler useQueueThenThrowScheduler() {
        QueueThenThrowScheduler queueing = new QueueThenThrowScheduler();
        scheduler = queueing;
        access = new FakeAccess(scheduler);
        bridge = new ModernSkriptBridge(null, temp, scheduler, access);
        return queueing;
    }

    private BlockingSubmissionScheduler useBlockingSubmissionScheduler() {
        BlockingSubmissionScheduler blockingScheduler = new BlockingSubmissionScheduler();
        scheduler = blockingScheduler;
        access = new FakeAccess(scheduler);
        bridge = new ModernSkriptBridge(null, temp, scheduler, access);
        return blockingScheduler;
    }

    private void completeLoadOnWorker() {
        runOffMain(() -> access.loadFuture.complete(new ScriptInfo()));
    }

    private void completeRealManagedLoadOnWorker() {
        runOffMain(() -> {
            access.managedCapture.open();
            access.managedCapture.close();
            access.loadFuture.complete(new ScriptInfo());
        });
    }

    private void runMainVerification(long verifyWindowMs) {
        scheduler.runMainTasks();
        scheduler.advanceTime(verifyWindowMs);
        scheduler.runDueTasks();
        scheduler.runMainTasks();
    }

    private void pumpMainSlices(int slices) {
        for (int slice = 0; slice < slices; slice++) {
            scheduler.advanceTime(10);
            scheduler.runDueTasks();
        }
        scheduler.runMainTasks();
    }

    private void terminateWhileStopIsBlocked(ReloadHandle handle) {
        CountDownLatch stopEntered = new CountDownLatch(1);
        CountDownLatch releaseStop = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        access.capture.blockStop(stopEntered, releaseStop);
        Thread worker = new Thread(() -> {
            try {
                awaitLatch(stopEntered);
                assertFalse(handle.completion().isDone(), "completed while load was alive");
                access.loadFuture.complete(new ScriptInfo());
            } catch (Throwable throwable) {
                failure.set(throwable);
            } finally {
                releaseStop.countDown();
            }
        }, "modern-bridge-stop-race-worker");
        worker.start();
        try {
            handle.cancel();
        } finally {
            releaseStop.countDown();
            joinWorker(worker);
        }
        if (failure.get() != null) {
            throw new AssertionError("stop-race worker failed", failure.get());
        }
    }

    private void runOffMain(Runnable action) {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        scheduler.setMainThread(false);
        Thread worker = new Thread(() -> {
            started.countDown();
            try {
                awaitLatch(release);
                action.run();
            } catch (Throwable throwable) {
                failure.set(throwable);
            } finally {
                done.countDown();
            }
        }, "modern-bridge-test-worker");
        worker.start();
        try {
            awaitLatch(started);
            release.countDown();
            awaitLatch(done);
        } finally {
            release.countDown();
            try {
                joinWorker(worker);
            } finally {
                scheduler.setMainThread(true);
            }
        }
        if (failure.get() != null) {
            throw new AssertionError("Off-main action failed", failure.get());
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "timed out waiting for test latch");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void joinWorker(Thread worker) {
        try {
            worker.join(TimeUnit.SECONDS.toMillis(5));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
        assertFalse(worker.isAlive(), "worker thread did not terminate");
    }

    private static Config config(Path file) throws Exception {
        if (!Files.exists(file)) Files.writeString(file, "key: value\n");
        return new Config(file.toFile(), false, false, ":");
    }

    private static Node node(Config config, int line) {
        return new SimpleNode("key", "", line, config.getMainNode());
    }

    /** Opens the real production capture without compiling against its B4/B5 constructor. */
    private static Object newRealManagedCapture() throws Exception {
        Class<?> accessType = Class.forName(
                "com.evoslabs.plugin.skript.ModernSkriptBridge$RealSkriptAccess");
        java.lang.reflect.Constructor<?> constructor = accessType.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object access = constructor.newInstance();
        java.lang.reflect.Method start = accessType.getDeclaredMethod("startRetainingLog");
        start.setAccessible(true);
        return start.invoke(access);
    }

    private static LogHandler realHandler(Object capture) throws Exception {
        java.lang.reflect.Field field = capture.getClass().getDeclaredField("handler");
        field.setAccessible(true);
        return (LogHandler) field.get(capture);
    }

    private static LogHandler unrelatedHandler() {
        return new LogHandler() {
            @Override
            public LogResult log(LogEntry entry) {
                return LogResult.CACHED;
            }
        };
    }

    private static HandlerList replaceCurrentHandlers(HandlerList replacement) throws Exception {
        ParserInstance parser = ParserInstance.get();
        java.lang.reflect.Field field = ParserInstance.class.getDeclaredField("handlers");
        field.setAccessible(true);
        HandlerList original = (HandlerList) field.get(parser);
        field.set(parser, replacement);
        return original;
    }

    private static void restoreCurrentHandlers(HandlerList original) throws Exception {
        ParserInstance parser = ParserInstance.get();
        java.lang.reflect.Field field = ParserInstance.class.getDeclaredField("handlers");
        field.setAccessible(true);
        field.set(parser, original);
    }

    private static Throwable openFailure(OpenCloseable closeable) {
        try {
            closeable.open();
            return null;
        } catch (Throwable throwable) {
            return throwable;
        }
    }

    private static Throwable closeFailure(OpenCloseable closeable) {
        try {
            closeable.close();
            return null;
        } catch (Throwable throwable) {
            return throwable;
        }
    }

    private static List<LogHandler> handlersOnCurrentThread() {
        List<LogHandler> handlers = new ArrayList<>();
        for (LogHandler handler : ParserInstance.get().getHandlers()) handlers.add(handler);
        return handlers;
    }

    private static int identityCountOnCurrentThread(LogHandler target) {
        int count = 0;
        for (LogHandler handler : ParserInstance.get().getHandlers()) {
            if (handler == target) count++;
        }
        return count;
    }

    /** Test-only cleanup on the thread that owns the real ParserInstance ThreadLocal. */
    private static void clearCurrentThreadHandlers() {
        while (true) {
            List<LogHandler> handlers = handlersOnCurrentThread();
            if (handlers.isEmpty()) return;
            handlers.get(0).stop();
        }
    }

    /** Records watchdog arming in the same event stream as Skript delegation. */
    private static final class RecordingScheduler extends FakeScheduler {
        private List<String> events = new ArrayList<>();
        private int watchdogArms;

        @Override
        public synchronized PluginScheduler.Handle runOnMainLater(Runnable task, long delayMs) {
            if (delayMs == ModernSkriptBridge.RETENTION_WATCHDOG_DELAY_MS) {
                watchdogArms++;
                events.add("watchdog-arm");
            }
            return super.runOnMainLater(task, delayMs);
        }
    }

    /** Holds the first off-main submission before it reaches the main queue. */
    private static final class BlockingSubmissionScheduler extends FakeScheduler {
        private final Thread mainThread = Thread.currentThread();
        private final CountDownLatch submissionEntered = new CountDownLatch(1);
        private final CountDownLatch releaseSubmission = new CountDownLatch(1);
        private final AtomicBoolean blockNextOffMainSubmission = new AtomicBoolean(true);

        @Override
        public boolean isMainThread() {
            return Thread.currentThread() == mainThread;
        }

        @Override
        public PluginScheduler.Handle runOnMain(Runnable task) {
            if (Thread.currentThread() != mainThread
                    && blockNextOffMainSubmission.compareAndSet(true, false)) {
                submissionEntered.countDown();
                awaitLatch(releaseSubmission);
            }
            return super.runOnMain(task);
        }
    }

    /** Rejects main-task submission while retaining FakeScheduler's manual task queue. */
    private static final class RejectingScheduler extends FakeScheduler {
        private final Thread mainThread = Thread.currentThread();
        private final AtomicInteger rejections = new AtomicInteger();
        private volatile boolean rejecting = true;

        @Override
        public boolean isMainThread() {
            return Thread.currentThread() == mainThread;
        }

        @Override
        public synchronized PluginScheduler.Handle runOnMain(Runnable task) {
            if (rejecting) throw rejection();
            return super.runOnMain(task);
        }

        @Override
        public synchronized PluginScheduler.Handle runOnMainLater(Runnable task, long delayMs) {
            if (rejecting) throw rejection();
            return super.runOnMainLater(task, delayMs);
        }

        private void rejecting(boolean rejecting) {
            this.rejecting = rejecting;
        }

        private IllegalStateException rejection() {
            rejections.incrementAndGet();
            return new IllegalStateException("scheduler rejected task");
        }
    }

    /** Accepts a callback into FakeScheduler's queue, then throws a submitted rejection. */
    private static final class QueueThenThrowScheduler extends FakeScheduler {
        private final Thread mainThread = Thread.currentThread();
        private boolean rejectMain;
        private boolean rejectLater;
        private int mainRejections;
        private int laterRejections;

        @Override
        public boolean isMainThread() {
            return Thread.currentThread() == mainThread;
        }

        private void armMain() {
            rejectMain = true;
        }

        private void armLater() {
            rejectLater = true;
        }

        @Override
        public synchronized PluginScheduler.Handle runOnMain(Runnable task) {
            PluginScheduler.Handle accepted = super.runOnMain(task);
            if (rejectMain) {
                rejectMain = false;
                mainRejections++;
                throw new QueueThenThrowException();
            }
            return accepted;
        }

        @Override
        public synchronized PluginScheduler.Handle runOnMainLater(Runnable task, long delayMs) {
            PluginScheduler.Handle accepted = super.runOnMainLater(task, delayMs);
            if (rejectLater) {
                rejectLater = false;
                laterRejections++;
                throw new QueueThenThrowException();
            }
            return accepted;
        }

        @Override
        public boolean wasSubmitted(RuntimeException rejection) {
            return rejection instanceof QueueThenThrowException;
        }
    }

    private static final class QueueThenThrowException extends RuntimeException {
    }

    /** Records the old blocking call and returns so the mechanical RED cannot hang. */
    private static final class TrackingFuture extends CompletableFuture<ScriptInfo> {
        private int getCalls;

        @Override
        public ScriptInfo get() {
            getCalls++;
            return null;
        }

        @Override
        public ScriptInfo get(long timeout, TimeUnit unit) {
            getCalls++;
            return null;
        }
    }

    private static final class FakeCapture implements ModernSkriptBridge.LogCapture {
        private final FakeScheduler scheduler;
        private final FakeAccess access;
        private final List<LogEntry> entries = new ArrayList<>();
        private int getLogCalls;
        private int stopCalls;
        private CountDownLatch stopEntered;
        private CountDownLatch releaseStop;
        private RuntimeException stopFailure;

        private FakeCapture(FakeScheduler scheduler, FakeAccess access) {
            this.scheduler = scheduler;
            this.access = access;
        }

        @Override
        public Collection<LogEntry> getLog() {
            access.record("getLog", scheduler);
            getLogCalls++;
            return new ArrayList<>(entries);
        }

        private void blockStop(CountDownLatch stopEntered, CountDownLatch releaseStop) {
            this.stopEntered = stopEntered;
            this.releaseStop = releaseStop;
        }

        private void failStop(RuntimeException stopFailure) {
            this.stopFailure = stopFailure;
        }

        @Override
        public void stop() {
            access.record("stop", scheduler);
            stopCalls++;
            if (stopEntered != null) {
                stopEntered.countDown();
                awaitLatch(releaseStop);
            }
            if (stopFailure != null) throw stopFailure;
        }
    }

    /** Observation only; all retention behavior remains the real production handler. */
    private static class TrackingHandler extends ModernSkriptBridge.ConcurrentRetainingLogHandler {
        protected int getLogCalls;
        protected int openCalls;
        protected int closeCalls;

        @Override
        public Collection<LogEntry> getLog() {
            getLogCalls++;
            return super.getLog();
        }

        @Override
        public void open() {
            openCalls++;
            super.open();
        }

        @Override
        public void close() {
            closeCalls++;
            beforeClose();
            super.close();
        }

        protected void beforeClose() {
        }
    }

    /** Observation-only real handler for Matrix-A thread/result/raw-logger proofs. */
    private static class MatrixHandler extends TrackingHandler {
        private final List<LogHandler.LogResult> results = new CopyOnWriteArrayList<>();
        private final List<String> openThreads = new CopyOnWriteArrayList<>();
        private final List<String> closeThreads = new CopyOnWriteArrayList<>();

        @Override
        public LogHandler.LogResult log(LogEntry entry) {
            LogHandler.LogResult result = super.log(entry);
            results.add(result);
            return result;
        }

        @Override
        public synchronized void open() {
            openThreads.add(Thread.currentThread().getName());
            super.open();
        }

        @Override
        public synchronized void close() {
            closeThreads.add(Thread.currentThread().getName());
            super.close();
        }
    }

    /** Delegate open fails before any registration can occur. */
    private static final class OpenBeforeRegistrationHandler extends TrackingHandler {
        private final RuntimeException failure =
                new IllegalStateException("matrix open before registration");
        private int attempts;

        @Override
        public void open() {
            attempts++;
            throw failure;
        }
    }

    /** Delegate close deregisters and only then throws. */
    private static final class AfterDeregistrationCloseHandler extends TrackingHandler {
        private final RuntimeException failure =
                new IllegalStateException("matrix close after deregistration");

        @Override
        public void close() {
            super.close();
            throw failure;
        }
    }

    /** Skript's final stop removes the handler before onStop throws. */
    private static final class OnStopFailureHandler extends TrackingHandler {
        private final RuntimeException failure =
                new IllegalStateException("matrix onStop after deregistration");

        @Override
        protected void onStop() {
            throw failure;
        }
    }

    /** Genuine close failure before deregistration: super.close() is never called. */
    private static final class AlwaysFailCloseHandler extends TrackingHandler {
        @Override
        protected void beforeClose() {
            throw new IllegalStateException("injected close failure before deregistration");
        }
    }

    /** Open registers and then throws; close failure is independently selectable. */
    private static class OpenFailureHandler extends TrackingHandler {
        private final RuntimeException openFailure =
                new IllegalStateException("injected open failure after registration");
        private final RuntimeException closeFailure =
                new IllegalStateException("injected cleanup close failure");
        private boolean failClose;

        @Override
        public void open() {
            super.open();
            throw openFailure;
        }

        @Override
        protected void beforeClose() {
            if (failClose) throw closeFailure;
        }
    }

    /** First close creates an unrelated head and fails; later outcome is selectable. */
    private static final class OutOfOrderFirstCloseHandler extends TrackingHandler {
        private final LogHandler unrelated = unrelatedHandler();
        private final boolean succeedOnSecond;

        private OutOfOrderFirstCloseHandler(boolean succeedOnSecond) {
            this.succeedOnSecond = succeedOnSecond;
        }

        @Override
        protected void beforeClose() {
            if (closeCalls == 1) {
                unrelated.open();
                throw new IllegalStateException("first close failure with unrelated head");
            }
            if (!succeedOnSecond) {
                throw new IllegalStateException("repeated close failure " + closeCalls);
            }
        }
    }

    /** HandlerList whose next iteration fails once, then recovers normally. */
    private static final class FlakyHandlerList extends HandlerList {
        private boolean failNext;
        private int failures;
        private int failAfterSuccessfulReads = -1;
        private int successfulReads;

        private void failNext() {
            failNext = true;
        }

        private void failAfterSuccessfulReads(int count) {
            successfulReads = 0;
            failAfterSuccessfulReads = count;
        }

        private void disarm() {
            failNext = false;
            failAfterSuccessfulReads = -1;
            successfulReads = 0;
        }

        @Override
        public java.util.Iterator<LogHandler> iterator() {
            if (failNext) {
                failNext = false;
                failures++;
                throw new IllegalStateException("injected inspection failure");
            }
            if (failAfterSuccessfulReads >= 0) {
                if (successfulReads == failAfterSuccessfulReads) {
                    failAfterSuccessfulReads = -1;
                    failures++;
                    throw new IllegalStateException("injected later inspection failure");
                }
                successfulReads++;
            }
            return super.iterator();
        }
    }

    /** Registers successfully, then optionally arms a post-open inspection failure. */
    private static final class ArmInspectionFailureHandler extends TrackingHandler {
        private final FlakyHandlerList handlers;
        private boolean armAfterOpen = true;

        private ArmInspectionFailureHandler(FlakyHandlerList handlers) {
            this.handlers = handlers;
        }

        private void armAfterOpen(boolean arm) {
            armAfterOpen = arm;
        }

        @Override
        public void open() {
            super.open();
            if (armAfterOpen) handlers.failNext();
        }
    }

    /** Second open registers and then externally pops every handler to direct zero. */
    private static final class MultiPopOpenHandler extends TrackingHandler {
        @Override
        public void open() {
            super.open();
            if (openCalls == 2) clearCurrentThreadHandlers();
        }
    }

    /** Close removes the expected head and then externally pops the remaining handlers. */
    private static final class MultiPopCloseHandler extends TrackingHandler {
        @Override
        public void close() {
            super.close();
            clearCurrentThreadHandlers();
        }
    }

    /** Real ManagedLogCapture logic with one observation counter for legacy stop calls. */
    private static final class TrackingManagedCapture extends ModernSkriptBridge.ManagedLogCapture {
        private int stopCalls;

        private TrackingManagedCapture(TrackingHandler handler) {
            super(handler);
        }

        @Override
        public void stop() {
            stopCalls++;
            super.stop();
        }
    }

    private static final class FakeAccess implements ModernSkriptBridge.SkriptAccess {
        private final FakeScheduler scheduler;
        private final TrackingFuture loadFuture = new TrackingFuture();
        private final FakeCapture capture;
        private final List<String> offMainCalls = new CopyOnWriteArrayList<>();
        private List<String> events = new ArrayList<>();
        private final List<Boolean> loadMainFlags = new ArrayList<>();
        private final List<LogEntry> loggedEntries = new ArrayList<>();
        private Set<Script> loaded = Set.of();
        private boolean async = true;
        private boolean completeInline;
        private int startCalls;
        private int loadCalls;
        private int logAllCalls;
        private int isAsyncCalls;
        private int loadedScriptsCalls;
        // Real production-managed capture plus the closeable loadScripts received.
        private boolean useManagedCapture;
        private boolean exactManagedCapture;
        private TrackingHandler managedHandler;
        private ModernSkriptBridge.ManagedLogCapture managedCapture;
        private ModernSkriptBridge.LogCapture captureOverride;
        private OpenCloseable lastCloseable;
        // Core-2/3 test-only, one-shot side-effect interception points.
        private Runnable startRetainingLogHook;
        private Runnable loadScriptsHook;
        private Runnable loadedScriptsHook;
        private Runnable logAllHook;
        private RuntimeException logAllFailure;
        private Runnable isAsyncHook;
        private RuntimeException isAsyncFailure;

        private FakeAccess(FakeScheduler scheduler) {
            this.scheduler = scheduler;
            this.capture = new FakeCapture(scheduler, this);
        }

        private void record(String call, FakeScheduler scheduler) {
            if (!scheduler.isMainThread()) offMainCalls.add(call);
        }

        private void useExactManagedCapture(TrackingHandler handler) {
            useManagedCapture = true;
            exactManagedCapture = true;
            managedHandler = handler;
        }

        private int managedStopCalls() {
            return ((TrackingManagedCapture) managedCapture).stopCalls;
        }

        @Override
        public Set<Script> loadedScripts() {
            record("loadedScripts", scheduler);
            loadedScriptsCalls++;
            Runnable hook = loadedScriptsHook;
            loadedScriptsHook = null;
            if (hook != null) hook.run();
            return loaded;
        }

        @Override
        public ScriptInfo unloadScripts(Set<Script> scripts) {
            record("unloadScripts", scheduler);
            events.add("unloadScripts");
            return new ScriptInfo();
        }

        @Override
        public CompletableFuture<ScriptInfo> loadScripts(Set<File> files, OpenCloseable closeable) {
            record("loadScripts", scheduler);
            events.add("loadScripts");
            loadCalls++;
            lastCloseable = closeable;
            loadMainFlags.add(scheduler.isMainThread());
            Runnable hook = loadScriptsHook;
            loadScriptsHook = null;
            if (hook != null) hook.run();
            if (completeInline) loadFuture.complete(new ScriptInfo());
            return loadFuture;
        }

        @Override
        public boolean isAsync() {
            record("isAsync", scheduler);
            isAsyncCalls++;
            Runnable hook = isAsyncHook;
            isAsyncHook = null;
            RuntimeException failure = isAsyncFailure;
            isAsyncFailure = null;
            if (hook != null) hook.run();
            if (failure != null) throw failure;
            return async;
        }

        @Override
        public ModernSkriptBridge.LogCapture startRetainingLog() {
            record("startRetainingLog", scheduler);
            startCalls++;
            if (captureOverride != null) return captureOverride;
            if (!useManagedCapture) return capture;
            if (managedHandler == null) managedHandler = new TrackingHandler();
            managedCapture = exactManagedCapture
                    ? new ModernSkriptBridge.ManagedLogCapture(managedHandler)
                    : new TrackingManagedCapture(managedHandler);
            Runnable hook = startRetainingLogHook;
            startRetainingLogHook = null;
            if (hook != null) hook.run();
            return managedCapture;
        }

        @Override
        public void logAll(Collection<LogEntry> entries) {
            record("logAll", scheduler);
            logAllCalls++;
            loggedEntries.addAll(entries);
            Runnable hook = logAllHook;
            logAllHook = null;
            RuntimeException failure = logAllFailure;
            logAllFailure = null;
            if (hook != null) hook.run();
            if (failure != null) throw failure;
        }
    }
}
