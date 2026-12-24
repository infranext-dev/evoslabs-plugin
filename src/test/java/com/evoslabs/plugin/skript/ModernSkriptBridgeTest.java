package com.evoslabs.plugin.skript;

import ch.njol.skript.ScriptLoader.ScriptInfo;
import ch.njol.skript.config.Config;
import ch.njol.skript.config.Node;
import ch.njol.skript.config.SimpleNode;
import ch.njol.skript.log.LogEntry;
import ch.njol.util.OpenCloseable;
import com.evoslabs.plugin.skript.SkriptBridge.Diagnostic;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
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

    private static final class FakeAccess implements ModernSkriptBridge.SkriptAccess {
        private final FakeScheduler scheduler;
        private final TrackingFuture loadFuture = new TrackingFuture();
        private final FakeCapture capture;
        private final List<String> offMainCalls = new CopyOnWriteArrayList<>();
        private final List<Boolean> loadMainFlags = new ArrayList<>();
        private final List<LogEntry> loggedEntries = new ArrayList<>();
        private Set<Script> loaded = Set.of();
        private boolean async = true;
        private boolean completeInline;
        private int startCalls;
        private int loadCalls;
        private int logAllCalls;

        private FakeAccess(FakeScheduler scheduler) {
            this.scheduler = scheduler;
            this.capture = new FakeCapture(scheduler, this);
        }

        private void record(String call, FakeScheduler scheduler) {
            if (!scheduler.isMainThread()) offMainCalls.add(call);
        }

        @Override
        public Set<Script> loadedScripts() {
            record("loadedScripts", scheduler);
            return loaded;
        }

        @Override
        public ScriptInfo unloadScripts(Set<Script> scripts) {
            record("unloadScripts", scheduler);
            return new ScriptInfo();
        }

        @Override
        public CompletableFuture<ScriptInfo> loadScripts(Set<File> files, OpenCloseable closeable) {
            record("loadScripts", scheduler);
            loadCalls++;
            loadMainFlags.add(scheduler.isMainThread());
            if (completeInline) loadFuture.complete(new ScriptInfo());
            return loadFuture;
        }

        @Override
        public boolean isAsync() {
            record("isAsync", scheduler);
            return async;
        }

        @Override
        public ModernSkriptBridge.LogCapture startRetainingLog() {
            record("startRetainingLog", scheduler);
            startCalls++;
            return capture;
        }

        @Override
        public void logAll(Collection<LogEntry> entries) {
            record("logAll", scheduler);
            logAllCalls++;
            loggedEntries.addAll(entries);
        }
    }
}
