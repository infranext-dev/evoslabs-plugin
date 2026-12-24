package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.skript.SkriptBridge;
import com.evoslabs.plugin.testutil.FakeEvosApi;
import com.evoslabs.plugin.testutil.JobRunnerHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncJobRunnerTest {
    @TempDir
    Path temp;

    @Test
    void timeoutWaitsForActualReloadAndPostsExactlyOnce() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        h.runMainTasks();

        h.advanceTime(60_001L);
        h.runDueTasksConcurrently();

        assertEquals(0, h.postedResults().size(), "timeout posted before actual reload termination");
        assertTrue(h.runner().isRunning(), "timeout cleared running while the handle was alive");
        assertTrue(h.bridge().cancelMainFlags().contains(false),
                "timeout did not cooperatively cancel off-main");

        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();
        assertEquals(1, h.postedResults().size());
        assertEquals(1, timeoutDiagnostics(h.postedResults().get(0)));

        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();
        assertEquals(1, h.postedResults().size(), "late work posted a duplicate result");
        assertEquals(1, timeoutDiagnostics(h.postedResults().get(0)));
        assertFalse(h.runner().isRunning());
        assertTrue(h.bridge().offMainCalls().isEmpty(), h.bridge().offMainCalls()::toString);
        h.assertNoTaskFailures();
    }

    @Test
    void reloadLongerThanFifteenSecondsCanSucceed() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();

        h.advanceTime(20_000L);
        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size());
        assertTrue(h.postedResults().get(0).ok, "a 20-second load was failed by the old 15-second wait");
        assertTrue(h.postedResults().get(0).reloaded);
        assertEquals(0, timeoutDiagnostics(h.postedResults().get(0)));
        h.assertNoTaskFailures();
    }

    @Test
    void initialMainWaitDoesNotBlockAsyncWorker() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.claimJob("job-1");
        CountDownLatch initialDone = new CountDownLatch(1);
        Thread initialAsync = new Thread(() -> {
            try {
                h.scheduler().runAsyncTasks();
            } finally {
                initialDone.countDown();
            }
        }, "initial-main-wait-probe");
        initialAsync.start();
        boolean blockedWaitingForMain = !initialDone.await(5, TimeUnit.SECONDS);

        // Release the old wait and let either implementation finish its
        // preparation before asserting, so a RED cannot leave a worker behind.
        h.advanceTime(20_000L);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (initialAsync.isAlive() && System.nanoTime() < deadline) {
            h.runMainTasks();
            initialAsync.join(10L);
        }
        assertFalse(initialAsync.isAlive(), "initial async worker remained stranded during cleanup");
        h.runDueTasksConcurrently();
        if (!h.bridge().requests().isEmpty() && h.postedResults().isEmpty()) {
            h.completeReloadSuccessfully();
        }
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertFalse(blockedWaitingForMain,
                "async worker blocked in the independent initial-main wait");
        assertEquals(1, h.postedResults().size());
        assertTrue(h.postedResults().get(0).ok);
        h.assertNoTaskFailures();
    }

    @Test
    void exceptionAndLateVerificationPostOnce() throws Exception {
        JobRunnerHarness startFailure = new JobRunnerHarness(temp.resolve("start"));
        startFailure.bridge().reloadFailure(new IllegalStateException("start-boom"));
        startFailure.startJob();
        startFailure.runDueTasksConcurrently();
        assertEquals(1, startFailure.postedResults().size());
        startFailure.runDueTasksConcurrently();
        assertEquals(1, startFailure.postedResults().size());

        JobRunnerHarness asyncFailure = new JobRunnerHarness(temp.resolve("async"));
        asyncFailure.api().failSnapshot(new IllegalStateException("http-boom"));
        asyncFailure.startJob();
        asyncFailure.runDueTasksConcurrently();
        asyncFailure.runDueTasksConcurrently();
        assertEquals(1, asyncFailure.postedResults().size(),
                "asynchronous HTTP failure did not converge exactly once");
        assertFalse(asyncFailure.postedResults().get(0).ok);
        asyncFailure.assertNoTaskFailures();

        JobRunnerHarness late = new JobRunnerHarness(temp.resolve("late"), 60_000L, 5_000L, false);
        late.startJob();
        assertEquals(0, late.postedResults().size(), "legacy verification ran without its delay");
        late.advanceTime(5_000L);
        late.runDueTasksConcurrently();
        late.runDueTasksConcurrently();
        assertEquals(1, late.postedResults().size(), "late verification duplicated the result");
        late.assertNoTaskFailures();
    }

    @Test
    void timeoutBeforeMainStartPostsOnce() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        assertEquals(JobRunner.RunResult.ACCEPTED, h.claimJob("job-1"));

        h.advanceTime(60_001L);
        h.runDueTasksConcurrently();
        h.runDueTasksConcurrently();

        assertTrue(h.bridge().requests().isEmpty(), "a canceled main start reached the bridge");
        assertEquals(1, h.postedResults().size());
        assertFalse(h.postedResults().get(0).ok);
        assertEquals(1, timeoutDiagnostics(h.postedResults().get(0)));
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void secondJobWaitsForFirstTerminalResult() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        assertEquals(JobRunner.RunResult.ACCEPTED, h.claimJob("job-2"));
        assertEquals(JobRunner.RunResult.BUSY, h.claimJob("job-3"));
        assertTrue(h.runner().isRunning());
        assertEquals(1, h.bridge().requests().size());

        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        assertEquals(1, h.postedResults().size(), "first job did not finish before handoff");
        assertTrue(h.runner().isRunning(), "handoff was dropped when the first job finished");

        h.runDueTasksConcurrently();
        assertEquals(2, h.bridge().requests().size(), "handoff did not start after the first finalizer");
        assertEquals(1, h.postedResults().size(), "handoff posted before its own reload completed");

        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(2, h.postedResults().size());
        assertEquals(Set.of("job-1", "job-2"), h.postedCalls().stream()
                .map(FakeEvosApi.PostedResult::jobId)
                .collect(Collectors.toSet()));
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void runHandoffAndClosedBoundaries() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        assertEquals(JobRunner.RunResult.ACCEPTED, h.claimJob("job-1"));
        assertEquals(JobRunner.RunResult.ACCEPTED, h.claimJob("job-2"));
        assertEquals(JobRunner.RunResult.BUSY, h.claimJob("job-3"));
        assertTrue(h.runner().isRunning());

        CompletableFuture<Void> close = h.closeRunner();
        assertSame(close, h.closeRunner());
        assertEquals(JobRunner.RunResult.CLOSED, h.claimJob("job-4"));
        h.runDueTasksConcurrently();
        assertTrue(close.isDone(), "close did not drain not-started accepted work");
        assertEquals(2, h.postedResults().size(), "each accepted job must converge exactly once");
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void rejectingCompletionOffMainConvergesWithoutMainOnlyAccess() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        h.rejectMain(true);
        h.rejectMainLater(true);

        Thread completionWorker = new Thread(h::completeReloadSuccessfully, "late-reload-completion");
        completionWorker.start();
        completionWorker.join(5_000L);
        assertFalse(completionWorker.isAlive());

        h.rejectMain(false);
        h.rejectMainLater(false);
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size(), "off-main rejection stranded the terminal result");
        assertFalse(h.runner().isRunning());
        assertTrue(h.bridge().offMainCalls().isEmpty(), h.bridge().offMainCalls()::toString);
        assertTrue(h.rejections() > 0);
        h.assertNoTaskFailures();
    }

    @Test
    void rejectingFinalizationConvergesAndPostsOnce() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        h.completeReloadSuccessfully();
        h.rejectAsync(true);

        h.runMainTasks();
        h.rejectAsync(false);
        h.awaitPostCount(1);
        h.awaitNotRunning();
        h.runDueTasksConcurrently();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size(), "finalization rejection lost the only result");
        assertFalse(h.runner().isRunning());
        assertTrue(h.rejections() > 0);
        h.assertNoTaskFailures();
    }

    @Test
    void mainFinalizationRejectionUsesDaemonOffMain() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        h.completeReloadSuccessfully();
        h.rejectAsync(true);
        h.runMainTasks();
        h.awaitPostCount(1);
        h.awaitNotRunning();
        h.rejectAsync(false);
        h.closeRunner().get(5, TimeUnit.SECONDS);

        assertEquals(List.of(false), h.api().postMainFlags(),
                "async state/HTTP ran on the server thread after rejection");
        assertEquals(List.of("evoslabs-sync-finalizer"), h.api().postThreadNames(),
                "main rejection did not use the daemon fallback");
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void offMainFinalizationRejectionRunsAsyncStateAndHttpDirectly() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.claimJob("job-1");
        h.rejectAsync(true);
        h.advanceTime(60_001L);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();

        Thread worker = new Thread(() -> {
            try {
                h.scheduler().runAsyncTasks();
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
            }
        }, "off-main-finalizer-probe");
        worker.start();
        joinWorker(worker);
        if (workerFailure.get() != null) throw new AssertionError(workerFailure.get());

        h.awaitPostCount(1);
        h.closeRunner().get(5, TimeUnit.SECONDS);
        h.awaitNotRunning();
        h.rejectAsync(false);

        assertEquals(1, h.postedResults().size());
        assertEquals(List.of("off-main-finalizer-probe"), h.api().postThreadNames(),
                "finalize did not run inline on the rejecting worker");
        assertEquals(1, h.rejections(), "real-worker finalizer branch did not reject exactly once");
        assertFalse(h.runner().isRunning());
        assertTrue(h.bridge().requests().isEmpty());
        assertTrue(h.bridge().offMainCalls().isEmpty(), h.bridge().offMainCalls()::toString);
        h.assertNoTaskFailures();
    }

    @Test
    void offMainCloseWithPendingCompletionConvergesAfterMainRejection() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        Thread completionWorker = new Thread(h::completeReloadSuccessfully, "pending-completion-probe");
        completionWorker.start();
        joinWorker(completionWorker);

        // The completion callback has fired and its main task is pending, but
        // that task has not run. Close off-main with new main submissions rejected.
        h.rejectMain(true);
        AtomicReference<CompletableFuture<Void>> closeReference = new AtomicReference<>();
        AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        Thread closeWorker = new Thread(() -> {
            try {
                closeReference.set(h.closeRunner());
            } catch (Throwable throwable) {
                closeFailure.set(throwable);
            }
        }, "off-main-close-probe");
        closeWorker.start();
        joinWorker(closeWorker);
        if (closeFailure.get() != null) throw new AssertionError(closeFailure.get());

        // Do not run main tasks: the already-fired completion must converge
        // through the off-main rejection path itself.
        Thread asyncDrain = new Thread(h.scheduler()::runAsyncTasks, "close-rejection-async-drain");
        asyncDrain.start();
        joinWorker(asyncDrain);

        CompletableFuture<Void> close = closeReference.get();
        assertTrue(close.isDone(), "pending completion was stranded by off-main close rejection");
        assertEquals(1, h.postedResults().size());
        assertFalse(h.runner().isRunning());
        assertTrue(h.bridge().offMainCalls().isEmpty(), h.bridge().offMainCalls()::toString);
        h.assertNoTaskFailures();
    }

    @Test
    void offMainCloseRejectionWaitsForLiveReload() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        h.rejectMain(true);
        AtomicReference<CompletableFuture<Void>> closeReference = new AtomicReference<>();
        Thread closeWorker = new Thread(() -> closeReference.set(h.closeRunner()), "live-off-main-close");
        closeWorker.start();
        joinWorker(closeWorker);

        assertEquals(0, h.postedResults().size(), "close posted while Skript was alive");
        assertTrue(h.runner().isRunning());
        assertFalse(closeReference.get().isDone());

        Thread completionWorker = new Thread(h::completeReloadSuccessfully, "live-late-completion");
        completionWorker.start();
        joinWorker(completionWorker);
        Thread asyncDrain = new Thread(h.scheduler()::runAsyncTasks, "live-close-async-drain");
        asyncDrain.start();
        joinWorker(asyncDrain);

        assertTrue(closeReference.get().isDone());
        assertEquals(1, h.postedResults().size());
        assertFalse(h.runner().isRunning());
        assertTrue(h.bridge().offMainCalls().isEmpty(), h.bridge().offMainCalls()::toString);
        h.assertNoTaskFailures();
    }

    @Test
    void handoffWaitsForClaimCaptureBeforePromotion() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        CountDownLatch fingerprintEntered = new CountDownLatch(1);
        CountDownLatch releaseFingerprint = new CountDownLatch(1);
        h.controlFingerprint(2, fingerprintEntered, releaseFingerprint,
                new IllegalStateException("claim-2"));
        AtomicReference<JobRunner.RunResult> secondResult = new AtomicReference<>();
        Thread claimWorker = new Thread(() -> secondResult.set(h.claimJob("job-2")), "blocked-claim-2");
        claimWorker.start();
        assertTrue(fingerprintEntered.await(5, TimeUnit.SECONDS));

        int pendingMainBeforeRelease;
        int postsBeforeRelease;
        try {
            h.completeReloadSuccessfully();
            h.runMainTasks();
            h.runAsyncTasks();
            pendingMainBeforeRelease = h.scheduler().pendingMainTaskCount();
            postsBeforeRelease = h.postedResults().size();
        } finally {
            releaseFingerprint.countDown();
        }
        joinWorker(claimWorker);
        h.runDueTasksConcurrently();

        assertEquals(0, pendingMainBeforeRelease,
                "handoff was activated before claim-time fingerprint capture completed");
        assertEquals(1, postsBeforeRelease, "handoff posted before claim capture completed");
        assertEquals(JobRunner.RunResult.ACCEPTED, secondResult.get());
        assertEquals(1, h.bridge().requests().size(), "claim failure still reached Skript");
        FakeEvosApi.PostedResult second = h.postedCalls().stream()
                .filter(call -> "job-2".equals(call.jobId()))
                .findFirst()
                .orElseThrow();
        assertTrue(second.result().errors.stream()
                        .anyMatch(diagnostic -> diagnostic.message.contains("claim-2")),
                "late claimFailure was ignored during handoff promotion");
        h.assertNoTaskFailures();
    }

    @Test
    void closeWaitsForInflightSnapshot() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.claimJob("job-1");
        h.runMainTasks();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockSnapshot(entered, release);
        Thread preparationWorker = new Thread(h.scheduler()::runAsyncTasks, "blocked-snapshot");
        preparationWorker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        EarlyClose early = closeDuringPreparation(h);
        release.countDown();
        joinWorker(preparationWorker);
        h.runDueTasksConcurrently();

        assertEarlyCloseDeferred(early);
        assertTrue(h.bridge().loadedMainFlags().isEmpty(), "late snapshot submitted main work");
        assertFinishedAfterPreparation(h);
    }

    @Test
    void closeWaitsForInflightFiles() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockFiles(entered, release);
        driveToPlan(h);
        Thread preparationWorker = new Thread(h.scheduler()::runAsyncTasks, "blocked-files");
        preparationWorker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        EarlyClose early = closeDuringPreparation(h);
        release.countDown();
        joinWorker(preparationWorker);
        h.runDueTasksConcurrently();

        assertEarlyCloseDeferred(early);
        assertTrue(h.bridge().requests().isEmpty(), "late files callback submitted reload work");
        assertFinishedAfterPreparation(h);
    }

    @Test
    void closeWaitsForInflightFileSyncer() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.useManagedRoot(JobRunnerHarness.blockingNormalize(h.temp(), 2, entered, release));
        driveToPlan(h);
        Thread preparationWorker = new Thread(h.scheduler()::runAsyncTasks, "blocked-file-syncer");
        preparationWorker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS), "fileSyncer.apply was not reached");

        EarlyClose early = closeDuringPreparation(h);
        release.countDown();
        joinWorker(preparationWorker);
        h.runDueTasksConcurrently();

        assertEarlyCloseDeferred(early);
        assertTrue(h.bridge().requests().isEmpty(), "late fileSyncer callback submitted reload work");
        assertFinishedAfterPreparation(h);
    }

    @Test
    void repeatedCloseAndCancelWaitForLateLoadTermination() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();

        CompletableFuture<Void> first = h.closeRunner();
        CompletableFuture<Void> second = h.closeRunner();
        assertSame(first, second);
        assertFalse(first.isDone(), "close manufactured an early result for live work");
        assertEquals(0, h.postedResults().size());
        assertTrue(h.runner().isRunning());

        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();
        h.closeRunner();
        h.completeReloadSuccessfully();
        h.runDueTasksConcurrently();

        assertTrue(first.isDone(), "close future did not follow the terminal finalizer");
        assertEquals(1, h.postedResults().size());
        assertFalse(h.runner().isRunning());
        assertTrue(h.bridge().cancelMainFlags().contains(true),
                "close did not use main-shutdown cancel semantics");
        h.assertNoTaskFailures();
    }

    @Test
    void capturedTokenSurvivesMissingLocalTokenFile() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.deleteTokenFile();
        h.startJob();
        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedCalls().size());
        assertEquals(JobRunnerHarness.CLAIMED_TOKEN, h.postedCalls().get(0).token());
        assertEquals(JobRunnerHarness.CLAIMED_TOKEN, h.api().lastSnapshotToken());
        assertEquals(JobRunnerHarness.CLAIMED_TOKEN, h.api().lastFilesToken());
        h.assertNoTaskFailures();
    }

    @Test
    void closeDrainingDoesNotPostEarlyForLiveWork() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        CompletableFuture<Void> close = h.closeRunner();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();

        assertFalse(close.isDone());
        assertEquals(0, h.postedResults().size());
        assertTrue(h.runner().isRunning());

        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        assertTrue(close.isDone());
        assertEquals(1, h.postedResults().size());
        h.assertNoTaskFailures();
    }

    @Test
    void timeoutCompletionRaceHasOneTerminalTransitionAndDiagnostic() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        h.advanceTime(60_001L);
        CountDownLatch cancelEntered = new CountDownLatch(1);
        CountDownLatch releaseCancel = new CountDownLatch(1);
        h.bridge().blockNextCancel(cancelEntered, releaseCancel);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();

        Thread timeoutWorker = new Thread(() -> {
            try {
                h.scheduler().runAsyncTasks();
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
            }
        }, "timeout-race-timeout");
        timeoutWorker.start();
        assertTrue(cancelEntered.await(5, TimeUnit.SECONDS), "timeout never reached cooperative cancel");

        Thread completionWorker = new Thread(() -> {
            try {
                h.completeReloadSuccessfully();
            } catch (Throwable throwable) {
                workerFailure.compareAndSet(null, throwable);
            }
        }, "timeout-race-completion");
        completionWorker.start();
        h.runMainTasks();
        releaseCancel.countDown();
        timeoutWorker.join(5_000L);
        completionWorker.join(5_000L);
        assertFalse(timeoutWorker.isAlive());
        assertFalse(completionWorker.isAlive());
        if (workerFailure.get() != null) throw new AssertionError(workerFailure.get());

        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size(), "timeout/completion race posted more than once");
        assertEquals(1, timeoutDiagnostics(h.postedResults().get(0)));
        assertFalse(h.runner().isRunning());
        assertTrue(h.bridge().offMainCalls().isEmpty(), h.bridge().offMainCalls()::toString);
        h.assertNoTaskFailures();
    }

    @Test
    void timerSubmissionRejectionReportsSchedulerFailureNotTimeout() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.rejectAsyncLater(true);
        h.claimJob("job-1");
        h.runDueTasksConcurrently();

        assertEquals(0, h.clockMillis(), "test deadline elapsed before submission");
        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertEquals(0, timeoutDiagnostics(result),
                "timer submission rejection fabricated a deadline");
        assertTrue(result.errors.stream()
                        .anyMatch(diagnostic -> diagnostic.message.contains("scheduler rejected task")),
                "timer rejection did not preserve the scheduler failure");
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void diagnosticCapRetainsErrorPathsForState() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        saveInitialState(h);
        List<SkriptBridge.Diagnostic> diagnostics = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            diagnostics.add(new SkriptBridge.Diagnostic("other.sk", i, "error", "other-" + i));
        }
        diagnostics.add(new SkriptBridge.Diagnostic(
                JobRunnerHarness.SCRIPT, 201, "error", "target-error"));
        h.startJob();
        h.completeReload(report(diagnostics));
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size());
        assertEquals(200, h.postedResults().get(0).errors.size());
        SyncState.FileState file = h.stateStore().load().file(JobRunnerHarness.SCRIPT);
        assertEquals("old", file.loadedHash,
                "truncation hid the target file error and advanced loadedHash");
        assertEquals("failed", file.status);
        h.assertNoTaskFailures();
    }

    @Test
    void diagnosticCapRetainsUnattributedErrorForState() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        saveInitialState(h);
        List<SkriptBridge.Diagnostic> diagnostics = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            diagnostics.add(new SkriptBridge.Diagnostic("other.sk", i, "error", "other-" + i));
        }
        diagnostics.add(new SkriptBridge.Diagnostic(null, null, "error", "unattributed-error"));
        h.startJob();
        h.completeReload(report(diagnostics));
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size());
        assertEquals(200, h.postedResults().get(0).errors.size());
        SyncState.FileState file = h.stateStore().load().file(JobRunnerHarness.SCRIPT);
        assertEquals("old", file.loadedHash,
                "truncation hid the unattributed error and advanced loadedHash");
        assertEquals("failed", file.status);
        h.assertNoTaskFailures();
    }

    @Test
    void legacyVerificationWindowIsPreserved() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp, 60_000L, 5_000L, false);
        h.startJob();
        h.advanceTime(4_999L);
        h.runDueTasksConcurrently();
        assertEquals(0, h.postedResults().size());
        h.advanceTime(1L);
        h.runDueTasksConcurrently();
        assertEquals(1, h.postedResults().size());
        h.assertNoTaskFailures();
    }

    @Test
    void httpFailureDoesNotAdvancePlannedState() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        SyncState initial = new SyncState();
        initial.projectId = "project";
        initial.skriptVersion = "fake";
        SyncState.FileState file = initial.ensure(JobRunnerHarness.SCRIPT);
        file.writtenHash = "old";
        file.loadedHash = "old";
        file.revision = 0;
        file.status = "loaded";
        h.stateStore().save(initial);
        h.api().failFiles(new IllegalStateException("files-boom"));

        h.startJob();
        h.runDueTasksConcurrently();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size());
        SyncState after = h.stateStore().load();
        assertEquals("old", after.file(JobRunnerHarness.SCRIPT).writtenHash,
                "failed HTTP advanced state before a valid work result");
        assertEquals("old", after.file(JobRunnerHarness.SCRIPT).loadedHash);
        h.assertNoTaskFailures();
    }

    @Test
    void normalReportDiagnosticsAndLoadedStateArePreserved() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        SkriptBridge.ReloadReport report = new SkriptBridge.ReloadReport(
                true,
                false,
                List.of(new SkriptBridge.Diagnostic(
                        JobRunnerHarness.SCRIPT, 37, "warning", "careful")),
                Set.of(JobRunnerHarness.SCRIPT),
                true
        );
        h.completeReload(report);
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertTrue(result.ok);
        assertTrue(result.reloaded);
        assertEquals(1, result.warnings.size());
        assertEquals(JobRunnerHarness.SCRIPT, result.warnings.get(0).path);
        assertEquals(37, result.warnings.get(0).line);
        SyncState state = h.stateStore().load();
        assertEquals("hash-1", state.file(JobRunnerHarness.SCRIPT).loadedHash);
        assertEquals("loaded", state.file(JobRunnerHarness.SCRIPT).status);
        h.assertNoTaskFailures();
    }

    @Test
    void preparationExitAfterStartUsesActualReloadReport() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        saveInitialState(h);
        driveToPlan(h);
        CountDownLatch submitted = new CountDownLatch(1);
        CountDownLatch releaseSubmission = new CountDownLatch(1);
        h.blockNextMainAfterSubmission(submitted, releaseSubmission);
        Thread preparationWorker = new Thread(h.scheduler()::runAsyncTasks, "start-before-preparation-exit");
        preparationWorker.start();
        CompletableFuture<Void> close;
        try {
            assertTrue(submitted.await(5, TimeUnit.SECONDS), "reload start was not submitted");
            h.runMainTasks();
            assertEquals(1, h.bridge().requests().size());
            close = h.closeRunner();
            assertFalse(close.isDone(), "close finished while the reload handle was live");
            assertEquals(0, h.postedResults().size());
        } finally {
            releaseSubmission.countDown();
            joinWorker(preparationWorker);
        }

        SkriptBridge.ReloadReport actual = new SkriptBridge.ReloadReport(
                true,
                false,
                List.of(new SkriptBridge.Diagnostic(
                        JobRunnerHarness.SCRIPT, 91, "warning", "actual-report")),
                Set.of(JobRunnerHarness.SCRIPT),
                true
        );
        h.completeReload(actual);
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();
        close.get(5, TimeUnit.SECONDS);

        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertTrue(result.ok, "callback exit replaced the actual reload report");
        assertTrue(result.reloaded);
        assertEquals(0, result.errors.size(), () -> "fabricated diagnostics: " + errorMessages(result));
        assertEquals(1, result.warnings.size());
        assertEquals("actual-report", result.warnings.get(0).message);
        assertEquals(91, result.warnings.get(0).line);
        SyncState.FileState file = h.stateStore().load().file(JobRunnerHarness.SCRIPT);
        assertEquals("hash-1", file.loadedHash);
        assertEquals("loaded", file.status);
        assertTrue(h.bridge().offMainCalls().isEmpty(), h.bridge().offMainCalls()::toString);
        h.assertNoTaskFailures();
    }

    @Test
    void offMainCloseRejectionBeforeStartHasOneAccurateError() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.claimJob("job-1");
        h.rejectMain(true);
        AtomicReference<CompletableFuture<Void>> closeReference = new AtomicReference<>();
        Thread closeWorker = new Thread(
                () -> closeReference.set(h.closeRunner()), "pre-start-off-main-close");
        closeWorker.start();
        joinWorker(closeWorker);
        h.rejectMain(false);
        h.runAsyncWorkerWithMainDrain();
        closeReference.get().get(5, TimeUnit.SECONDS);

        assertEquals(1, h.postedResults().size());
        assertEquals(
                List.of("Sync runner close was rejected: IllegalStateException: scheduler rejected task"),
                errorMessages(h.postedResults().get(0)),
                "pre-start close rejection was misattributed or duplicated"
        );
        h.assertNoTaskFailures();
    }

    @Test
    void closeDuringFailedPreparationHasOneAccurateError() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.claimJob("job-1");
        h.runMainTasks();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockSnapshot(entered, release);
        h.api().failSnapshot(new IllegalStateException("http-boom"));
        Thread preparationWorker = new Thread(h.scheduler()::runAsyncTasks, "failed-preparation-close");
        preparationWorker.start();
        CompletableFuture<Void> close;
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            close = h.closeRunner();
            assertFalse(close.isDone(), "close did not drain failed preparation");
        } finally {
            release.countDown();
            joinWorker(preparationWorker);
        }
        h.runDueTasksConcurrently();
        close.get(5, TimeUnit.SECONDS);

        assertEquals(1, h.postedResults().size());
        assertEquals(
                List.of("The plugin could not complete the sync: IllegalStateException: http-boom"),
                errorMessages(h.postedResults().get(0)),
                "failed preparation was misattributed or duplicated during close"
        );
        h.assertNoTaskFailures();
    }

    @Test
    void startedReloadFailureKeepsSkriptAttribution() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.bridge().reloadFailure(new IllegalStateException("start-boom"));
        h.startJob();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size());
        assertEquals(
                List.of("Skript reload failed: IllegalStateException: start-boom"),
                errorMessages(h.postedResults().get(0))
        );
        h.assertNoTaskFailures();
    }

    @Test
    void closeDrainPreservesFirstNoReloadResult() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        saveInitialState(h);
        h.autoReload(false);
        driveToPlan(h);
        Object context = activeContext(h);
        Object contextLock = contextField(context, "lock");
        CountDownLatch buildingResult = new CountDownLatch(1);
        CountDownLatch releaseResult = new CountDownLatch(1);
        h.blockBuildResultClock(buildingResult, releaseResult);
        Thread preparationWorker = new Thread(h.scheduler()::runAsyncTasks, "no-reload-result-race");
        preparationWorker.start();
        assertTrue(buildingResult.await(5, TimeUnit.SECONDS), "no-reload result was not built");
        CompletableFuture<Void> close;
        synchronized (contextLock) {
            // Let buildResult return, then hold the terminal arbitration lock.
            // The stack condition proves the worker is inside finishOnce before
            // close lands, so the already-built result must be the first request.
            releaseResult.countDown();
            awaitBlockedIn(preparationWorker, "finishOnce");
            close = h.closeRunner();
            assertFalse(close.isDone(), "close bypassed the in-flight result arbitration");
        }
        joinWorker(preparationWorker);
        h.runDueTasksConcurrently();
        close.get(5, TimeUnit.SECONDS);

        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertTrue(result.ok, () -> "first result was replaced: " + errorMessages(result));
        assertFalse(result.reloaded);
        assertEquals(0, result.errors.size());
        assertEquals(1, result.scripts.size());
        assertEquals("written", result.scripts.get(0).status);
        SyncState.FileState file = h.stateStore().load().file(JobRunnerHarness.SCRIPT);
        assertEquals("hash-1", file.writtenHash, "first request lost its updateState flag");
        assertEquals("written", file.status);
        assertEquals("old", file.loadedHash);
        h.assertNoTaskFailures();
    }

    @Test
    void busyClaimDoesNotCaptureFingerprint() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        assertEquals(JobRunner.RunResult.ACCEPTED, h.claimJob("job-2"));
        int captured = h.fingerprintCalls();

        assertEquals(JobRunner.RunResult.BUSY, h.claimJob("job-3"));

        assertEquals(captured, h.fingerprintCalls(), "BUSY claim performed fingerprint work");
    }

    @Test
    void closedClaimDoesNotCaptureFingerprint() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.closeRunner();
        int captured = h.fingerprintCalls();

        assertEquals(JobRunner.RunResult.CLOSED, h.claimJob("job-1"));

        assertEquals(captured, h.fingerprintCalls(), "CLOSED claim performed fingerprint work");
    }

    @Test
    void submitThenThrowReloadStartRunsOnceWithoutTimeout() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        driveToPlan(h);
        Object context = activeContext(h);
        CountDownLatch beforeSubmission = new CountDownLatch(1);
        CountDownLatch releaseSubmission = new CountDownLatch(1);
        h.blockNextMainSubmission(beforeSubmission, releaseSubmission);
        h.submitThenThrowMain(true);
        Thread preparationWorker = new Thread(h.scheduler()::runAsyncTasks, "queued-start-submission");
        preparationWorker.start();
        assertTrue(beforeSubmission.await(5, TimeUnit.SECONDS), "start submission was not paused");
        AtomicInteger startExecutions = new AtomicInteger();
        Runnable startTask = () -> {
            startExecutions.incrementAndGet();
            invokeStartReload(h, context);
        };
        try {
            // This main-thread submission queues the task and then throws. The
            // rejection fallback and queued task must share one execution claim.
            invokeSubmitMain(h, context, startTask);
            h.submitThenThrowMain(false);
            h.runMainTasks();
        } finally {
            h.submitThenThrowMain(false);
            releaseSubmission.countDown();
            joinWorker(preparationWorker);
        }
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        int observedStartExecutions = startExecutions.get();

        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(1, observedStartExecutions, "queued start and inline fallback both executed");
        assertEquals(1, h.bridge().requests().size(), "duplicate reload start reached Skript");
        assertEquals(1, h.api().snapshotCount(), "duplicate preparation repeated snapshot HTTP");
        assertEquals(1, h.api().filesCount(), "duplicate preparation repeated files HTTP");
        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertEquals(0, timeoutDiagnostics(result),
                "duplicate start fabricated a timeout on healthy STARTED work");
        assertTrue(result.ok, () -> "unexpected terminal errors: " + errorMessages(result));
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void submitThenThrowAsyncPreparationRunsOnce() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.claimJob("job-1");
        h.runMainTasks();
        Object context = activeContext(h);
        h.scheduler().cancelDueAsyncTasks();
        h.submitThenThrowAsync(true);
        AtomicInteger preparationExecutions = new AtomicInteger();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Runnable preparation = () -> {
            preparationExecutions.incrementAndGet();
            invokePrepareHttp(h, context);
        };
        Thread submissionWorker = new Thread(() -> {
            try {
                invokeSubmitAsync(h, context, preparation);
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
            }
        }, "queued-async-preparation");
        submissionWorker.start();
        joinWorker(submissionWorker);
        if (workerFailure.get() != null) throw new AssertionError(workerFailure.get());
        h.submitThenThrowAsync(false);

        Thread queuedDrain = new Thread(h.scheduler()::runAsyncTasks, "queued-async-preparation-drain");
        queuedDrain.start();
        joinWorker(queuedDrain);
        int observedPreparations = preparationExecutions.get();
        int observedSnapshots = h.api().snapshotCount();
        int observedFiles = h.api().filesCount();

        h.scheduler().cancelAll();
        CompletableFuture<Void> close = h.closeRunner();
        h.runDueTasksConcurrently();
        close.get(5, TimeUnit.SECONDS);

        assertEquals(1, observedPreparations, "queued preparation and inline fallback both executed");
        assertEquals(1, observedSnapshots, "duplicate preparation repeated snapshot HTTP");
        assertEquals(0, observedFiles, "preparation unexpectedly reached files HTTP");
        assertEquals(0, h.bridge().requests().size());
        assertEquals(1, h.postedResults().size(), "submission race posted zero or duplicate results");
        assertEquals(0, timeoutDiagnostics(h.postedResults().get(0)));
        assertEquals(1, h.rejections(), "submit-then-throw branch was not exercised exactly once");
        h.assertNoTaskFailures();
    }

    @Test
    void terminalTimeoutDiagnosticSurvivesWireCap() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        saveInitialState(h);
        h.startJob();
        h.advanceTime(60_001L);
        h.runDueTasksConcurrently();
        assertEquals(0, h.postedResults().size(), "timeout posted before actual termination");
        List<SkriptBridge.Diagnostic> diagnostics = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            diagnostics.add(new SkriptBridge.Diagnostic("other.sk", i, "error", "other-" + i));
        }

        h.completeReload(report(diagnostics));
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertEquals(200, result.errors.size());
        assertEquals(1, timeoutDiagnostics(result),
                "wire cap chopped the terminal timeout diagnostic");
        SyncState.FileState file = h.stateStore().load().file(JobRunnerHarness.SCRIPT);
        assertEquals("old", file.loadedHash, "complete ErrorSummary protection was lost");
        assertEquals("failed", file.status);
        h.assertNoTaskFailures();
    }

    @Test
    void terminalDeferredDiagnosticSurvivesWireCap() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        h.rejectMain(true);
        AtomicReference<CompletableFuture<Void>> closeReference = new AtomicReference<>();
        Thread closeWorker = new Thread(
                () -> closeReference.set(h.closeRunner()), "deferred-cap-off-main-close");
        closeWorker.start();
        joinWorker(closeWorker);
        assertEquals(0, h.postedResults().size());
        h.rejectMain(false);
        List<SkriptBridge.Diagnostic> diagnostics = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            diagnostics.add(new SkriptBridge.Diagnostic("other.sk", i, "error", "other-" + i));
        }

        h.completeReload(report(diagnostics));
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();
        closeReference.get().get(5, TimeUnit.SECONDS);

        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertEquals(200, result.errors.size());
        long deferredCount = result.errors.stream()
                .filter(diagnostic -> diagnostic.message.contains("Skript reload failed"))
                .filter(diagnostic -> diagnostic.message.contains("scheduler rejected task"))
                .count();
        assertEquals(1, deferredCount, "wire cap chopped the terminal deferred diagnostic");
        assertEquals(0, timeoutDiagnostics(result));
        h.assertNoTaskFailures();
    }

    @Test
    void timeoutBeforeStartDrainsPreparationBeforePosting() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        saveInitialState(h);
        h.claimJob("job-1");
        h.runMainTasks();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockSnapshot(entered, release);
        Thread preparationWorker = new Thread(h.scheduler()::runAsyncTasks, "timeout-drain-preparation");
        preparationWorker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        h.advanceTime(60_001L);
        Thread timeoutWorker = new Thread(h.scheduler()::runAsyncTasks, "timeout-before-start-drain");
        timeoutWorker.start();
        joinWorker(timeoutWorker);

        int postsBeforeRelease = h.postedResults().size();
        boolean runningBeforeRelease = h.runner().isRunning();
        release.countDown();
        joinWorker(preparationWorker);
        h.runDueTasksConcurrently();

        assertEquals(0, postsBeforeRelease, "timeout posted before preparation drained");
        assertTrue(runningBeforeRelease, "timeout cleared running before preparation drained");
        assertEquals(1, h.postedResults().size(), "late preparation posted zero or duplicate results");
        assertEquals(1, timeoutDiagnostics(h.postedResults().get(0)));
        assertFalse(h.runner().isRunning(), "running did not clear in the terminal finalizer path");
        assertTrue(h.bridge().loadedMainFlags().isEmpty(), "late preparation submitted main work");
        assertEquals("old", h.stateStore().load().file(JobRunnerHarness.SCRIPT).writtenHash);
        h.assertNoTaskFailures();
    }

    @Test
    void queueThenThrowCloseKeepsMainCancellationEligible() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        h.submitThenThrowMain(true);
        AtomicReference<CompletableFuture<Void>> closeReference = new AtomicReference<>();
        AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        Thread closeWorker = new Thread(() -> {
            try {
                closeReference.set(h.closeRunner());
            } catch (Throwable throwable) {
                closeFailure.set(throwable);
            }
        }, "queue-throw-live-close");
        closeWorker.start();
        joinWorker(closeWorker);
        if (closeFailure.get() != null) throw new AssertionError(closeFailure.get());
        h.submitThenThrowMain(false);
        assertEquals(0, h.postedResults().size());
        assertFalse(closeReference.get().isDone());

        h.runMainTasks();
        List<Boolean> afterQueuedClose = List.copyOf(h.bridge().cancelMainFlags());
        CompletableFuture<Void> repeated = h.closeRunner();
        List<Boolean> afterRepeatedClose = List.copyOf(h.bridge().cancelMainFlags());
        assertSame(closeReference.get(), repeated);

        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();
        closeReference.get().get(5, TimeUnit.SECONDS);

        assertEquals(List.of(true), afterQueuedClose,
                "rejection fallback suppressed the queued main-shutdown cancellation");
        assertEquals(List.of(true, true), afterRepeatedClose,
                "repeated close did not retry main-shutdown cancellation");
        assertEquals(1, h.postedResults().size());
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void queueThenThrowCooperativeCancelStillRunsOffMain() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.startJob();
        Object context = activeContext(h);
        h.advanceTime(60_001L);
        h.submitThenThrowAsync(true);
        invokeOnTimeout(h, context);
        h.submitThenThrowAsync(false);

        h.runAsyncWorkerWithMainDrain();
        List<Boolean> cancelThreads = List.copyOf(h.bridge().cancelMainFlags());
        h.completeReloadSuccessfully();
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(List.of(false), cancelThreads,
                "rejection fallback suppressed queued cooperative cancellation");
        assertEquals(List.of(true), h.bridge().reloadMainFlags());
        assertEquals(1, h.postedResults().size());
        assertEquals(1, timeoutDiagnostics(h.postedResults().get(0)));
        assertEquals(1, h.rejections());
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void queueThenThrowTimeoutSchedulingKeepsQueuedTimeoutEligible() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        h.claimJob("job-1");
        h.runMainTasks();
        Object context = activeContext(h);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockSnapshot(entered, release);
        Thread preparationWorker = new Thread(h.scheduler()::runAsyncTasks, "timeout-submission-preparation");
        preparationWorker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        h.scheduler().cancelPendingAsyncTasks();
        h.submitThenThrowAsyncLater(true);
        invokeScheduleTimeout(h, context);
        h.submitThenThrowAsyncLater(false);
        h.advanceTime(60_001L);
        Thread timeoutWorker = new Thread(h.scheduler()::runAsyncTasks, "queued-timeout-submission");
        timeoutWorker.start();
        joinWorker(timeoutWorker);

        int postsBeforeRelease = h.postedResults().size();
        boolean runningBeforeRelease = h.runner().isRunning();
        release.countDown();
        joinWorker(preparationWorker);
        h.runDueTasksConcurrently();

        assertEquals(0, postsBeforeRelease, "timeout submission fallback posted before drain");
        assertTrue(runningBeforeRelease, "timeout submission fallback cleared running before drain");
        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertEquals(1, timeoutDiagnostics(result), "queued timeout callback was suppressed");
        assertTrue(result.errors.stream()
                        .anyMatch(diagnostic -> diagnostic.message.contains("scheduler rejected task")),
                "first scheduler-failure request was not preserved");
        assertEquals(1, h.rejections());
        assertTrue(h.bridge().loadedMainFlags().isEmpty());
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void queueThenThrowLegacyDelayedCompletionPostsOnce() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp, 60_000L, 5_000L, false);
        h.submitThenThrowMainLater(true);
        h.startJob();
        h.submitThenThrowMainLater(false);
        h.advanceTime(5_000L);
        h.runDueTasksConcurrently();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size());
        assertTrue(h.postedResults().get(0).ok);
        assertEquals(1, h.rejections());
        assertFalse(h.runner().isRunning());
        h.assertNoTaskFailures();
    }

    @Test
    void completionFailureDiagnosticSurvivesWireCap() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        saveInitialState(h);
        h.startJob();
        List<SkriptBridge.Diagnostic> diagnostics = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            diagnostics.add(new SkriptBridge.Diagnostic("other.sk", i, "error", "other-" + i));
        }

        h.bridge().completeReloadWithFailure(
                report(diagnostics), new IllegalStateException("completion-boom"));
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();

        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertEquals(200, result.errors.size());
        long completionFailures = result.errors.stream()
                .filter(diagnostic -> diagnostic.message.equals(
                        "Skript reload failed: IllegalStateException: completion-boom"))
                .count();
        assertEquals(1, completionFailures, "wire cap chopped the genuine completion failure");
        assertEquals(0, timeoutDiagnostics(result));
        SyncState.FileState file = h.stateStore().load().file(JobRunnerHarness.SCRIPT);
        assertEquals("old", file.writtenHash);
        assertEquals("old", file.loadedHash);
        assertEquals("loaded", file.status);
        h.assertNoTaskFailures();
    }

    @Test
    void completionDeferredAndTimeoutDiagnosticsSurviveWireCap() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness(temp);
        saveInitialState(h);
        h.startJob();
        h.advanceTime(60_001L);
        h.runDueTasksConcurrently();
        h.rejectMain(true);
        AtomicReference<CompletableFuture<Void>> closeReference = new AtomicReference<>();
        Thread closeWorker = new Thread(
                () -> closeReference.set(h.closeRunner()), "completion-cap-close");
        closeWorker.start();
        joinWorker(closeWorker);
        h.rejectMain(false);
        assertEquals(0, h.postedResults().size());
        List<SkriptBridge.Diagnostic> diagnostics = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            diagnostics.add(new SkriptBridge.Diagnostic("other.sk", i, "error", "other-" + i));
        }

        h.bridge().completeReloadWithFailure(
                report(diagnostics), new IllegalStateException("completion-boom"));
        h.runMainTasks();
        h.runAsyncWorkerWithMainDrain();
        h.runDueTasksConcurrently();
        closeReference.get().get(5, TimeUnit.SECONDS);

        assertEquals(1, h.postedResults().size());
        ApiTypes.SyncResult result = h.postedResults().get(0);
        assertEquals(200, result.errors.size());
        long completionFailures = result.errors.stream()
                .filter(diagnostic -> diagnostic.message.equals(
                        "Skript reload failed: IllegalStateException: completion-boom"))
                .count();
        long deferredFailures = result.errors.stream()
                .filter(diagnostic -> diagnostic.message.contains("Skript reload failed"))
                .filter(diagnostic -> diagnostic.message.contains("scheduler rejected task"))
                .count();
        assertEquals(1, completionFailures, "genuine completion failure was lost beside deferred/timeout");
        assertEquals(1, deferredFailures, "deferred failure was lost beside completion/timeout");
        assertEquals(1, timeoutDiagnostics(result), "timeout was lost beside completion/deferred");
        SyncState.FileState file = h.stateStore().load().file(JobRunnerHarness.SCRIPT);
        assertEquals("old", file.writtenHash);
        assertEquals("old", file.loadedHash);
        assertEquals("loaded", file.status);
        h.assertNoTaskFailures();
    }

    private static Object activeContext(JobRunnerHarness h) {
        try {
            Field active = SyncJobRunner.class.getDeclaredField("active");
            active.setAccessible(true);
            Object context = active.get(h.runner());
            if (context == null) throw new AssertionError("no active job context");
            return context;
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static Object contextField(Object context, String name) {
        try {
            Field field = context.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(context);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static void invokeSubmitMain(JobRunnerHarness h, Object context, Runnable task) {
        invokeRunner(h, "submitMain",
                new Class<?>[]{context.getClass(), Runnable.class, boolean.class},
                new Object[]{context, task, true});
    }

    private static void invokeSubmitAsync(JobRunnerHarness h, Object context, Runnable task) {
        invokeRunner(h, "submitAsync",
                new Class<?>[]{context.getClass(), Runnable.class, boolean.class},
                new Object[]{context, task, true});
    }

    private static void invokeStartReload(JobRunnerHarness h, Object context) {
        invokeRunner(h, "startReloadOnMain",
                new Class<?>[]{context.getClass()}, new Object[]{context});
    }

    private static void invokePrepareHttp(JobRunnerHarness h, Object context) {
        invokeRunner(h, "prepareHttp",
                new Class<?>[]{context.getClass()}, new Object[]{context});
    }

    private static void invokeOnTimeout(JobRunnerHarness h, Object context) {
        invokeRunner(h, "onTimeout",
                new Class<?>[]{context.getClass()}, new Object[]{context});
    }

    private static void invokeScheduleTimeout(JobRunnerHarness h, Object context) {
        invokeRunner(h, "scheduleTimeout",
                new Class<?>[]{context.getClass()}, new Object[]{context});
    }

    private static void invokeRunner(
            JobRunnerHarness h,
            String name,
            Class<?>[] parameterTypes,
            Object[] arguments
    ) {
        try {
            Method method = SyncJobRunner.class.getDeclaredMethod(name, parameterTypes);
            method.setAccessible(true);
            method.invoke(h.runner(), arguments);
        } catch (InvocationTargetException exception) {
            throw new AssertionError(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static void awaitBlockedIn(Thread worker, String methodName) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            for (StackTraceElement element : worker.getStackTrace()) {
                if (element.getClassName().equals(SyncJobRunner.class.getName())
                        && element.getMethodName().equals(methodName)) {
                    return;
                }
            }
            if (!worker.isAlive()) break;
            Thread.sleep(5L);
        }
        throw new AssertionError("worker did not reach " + methodName + ": " + worker.getName());
    }

    private static List<String> errorMessages(ApiTypes.SyncResult result) {
        return result.errors.stream().map(diagnostic -> diagnostic.message).toList();
    }

    private static void driveToPlan(JobRunnerHarness h) {
        assertEquals(JobRunner.RunResult.ACCEPTED, h.claimJob("job-1"));
        h.runMainTasks();
        h.runAsyncTasks();
        h.runMainTasks();
    }

    private static EarlyClose closeDuringPreparation(JobRunnerHarness h) {
        CompletableFuture<Void> close = h.closeRunner();
        h.runAsyncTasks();
        return new EarlyClose(close, close.isDone(), h.postedResults().size(), h.runner().isRunning());
    }

    private static void assertEarlyCloseDeferred(EarlyClose early) {
        assertFalse(early.closeDone(), "close completed while preparation I/O was blocked");
        assertEquals(0, early.posts(), "terminal POST raced in-flight preparation I/O");
        assertTrue(early.running(), "running cleared while preparation I/O was blocked");
        assertTrue(early.future().isDone(), "close did not finish after preparation exited");
    }

    private static void assertFinishedAfterPreparation(JobRunnerHarness h) {
        assertEquals(1, h.postedResults().size(), "late callback posted zero or duplicate results");
        assertFalse(h.runner().isRunning());
        assertTrue(h.bridge().offMainCalls().isEmpty(), h.bridge().offMainCalls()::toString);
        h.assertNoTaskFailures();
    }

    private static void saveInitialState(JobRunnerHarness h) throws Exception {
        SyncState initial = new SyncState();
        initial.projectId = "project";
        initial.skriptVersion = "fake";
        SyncState.FileState file = initial.ensure(JobRunnerHarness.SCRIPT);
        file.writtenHash = "old";
        file.loadedHash = "old";
        file.revision = 0;
        file.status = "loaded";
        h.stateStore().save(initial);
    }

    private static SkriptBridge.ReloadReport report(List<SkriptBridge.Diagnostic> diagnostics) {
        return new SkriptBridge.ReloadReport(
                true, false, diagnostics, Set.of(JobRunnerHarness.SCRIPT), true);
    }

    private static void joinWorker(Thread worker) throws InterruptedException {
        worker.join(5_000L);
        assertFalse(worker.isAlive(), "worker did not terminate: " + worker.getName());
    }

    private record EarlyClose(
            CompletableFuture<Void> future,
            boolean closeDone,
            int posts,
            boolean running
    ) {
    }

    private static int timeoutDiagnostics(ApiTypes.SyncResult result) {
        int count = 0;
        for (ApiTypes.Diagnostic diagnostic : result.errors) {
            if (diagnostic.path == null
                    && diagnostic.line == null
                    && "error".equals(diagnostic.severity)
                    && diagnostic.message != null
                    && diagnostic.message.toLowerCase().contains("timed out")) {
                count++;
            }
        }
        return count;
    }
}
