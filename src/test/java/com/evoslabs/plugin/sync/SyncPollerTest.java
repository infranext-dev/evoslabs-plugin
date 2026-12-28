package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.testutil.JobRunnerHarness;
import com.evoslabs.plugin.testutil.PollerHarness;
import com.evoslabs.plugin.util.PluginScheduler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class SyncPollerTest {

    @Test
    void heartbeatContinuesWhileJobIsActive() {
        PollerHarness h = new PollerHarness();
        h.runner().setRunning(true);

        h.tick();
        h.tick();

        assertEquals(2, h.api().pollCount());
        assertNotEquals(0, h.poller().lastSeenAt());
        assertEquals("project", h.poller().projectId());
        assertTrue(h.fingerprintMainFlags().stream().allMatch(Boolean::booleanValue),
                "fingerprint capture escaped the main scheduler slice");
        assertTrue(h.api().pollMainFlags().stream().allMatch(flag -> !flag),
                "poll HTTP ran on the main scheduler slice");
        h.assertNoTaskFailures();
    }

    @Test
    void serverInfoIsSentOnFirstPollAndOnlyWhenItChanges() {
        PollerHarness h = new PollerHarness();
        h.serverState(List.of("LuckPerms 5.4.7", "Skript 2.17.2"), true);

        h.tick();
        assertNotNull(h.api().lastPollInfo(), "first heartbeat did not send server info");
        assertEquals(List.of("LuckPerms 5.4.7", "Skript 2.17.2"),
                h.api().lastPollInfo().installedPlugins);
        assertEquals(Boolean.TRUE, h.api().lastPollInfo().permissionPluginPresent);

        h.tick();
        assertNull(h.api().lastPollInfo(), "unchanged heartbeat resent full plugin list");

        h.serverState(List.of("Skript 2.17.2"), false);
        h.tick();
        assertNotNull(h.api().lastPollInfo(), "changed server state was not resent");
        assertEquals(List.of("Skript 2.17.2"), h.api().lastPollInfo().installedPlugins);
        assertEquals(Boolean.FALSE, h.api().lastPollInfo().permissionPluginPresent);
        h.assertNoTaskFailures();
    }

    @Test
    void fingerprintCaptureIsOnMainAndHttpIsAsync() {
        PollerHarness h = new PollerHarness();

        h.tick();

        assertEquals(1, h.api().pollCount());
        assertEquals(List.of(true), h.fingerprintMainFlags());
        assertEquals(List.of(false), h.api().pollMainFlags());
        h.assertNoTaskFailures();
    }

    @Test
    void pollsDoNotOverlapWhileHttpIsBlocked() throws Exception {
        PollerHarness h = new PollerHarness();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockPoll(entered, release);
        h.tickThroughCapture();
        Thread worker = new Thread(h.scheduler()::runAsyncTasks, "blocked-poll");
        worker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        h.advanceTime(5_000L);
        h.runAsyncTasks();
        assertEquals(1, h.api().pollAttempts(), "a second poll overlapped the accepted HTTP call");
        assertTrue(h.poller().isBusy());

        release.countDown();
        PollerHarness.join(worker);
        h.runMainTasks();
        assertEquals(1, h.api().pollAttempts());
        assertEquals(1, h.api().pollCount());
        assertFalse(h.poller().isBusy());
        assertTrue(h.fingerprintMainFlags().stream().allMatch(Boolean::booleanValue));
        assertTrue(h.api().pollMainFlags().stream().allMatch(flag -> !flag));
        h.assertNoTaskFailures();
    }

    @Test
    void latePollAfterStopHasNoDispatchTokenViewOrLogEffects() throws Exception {
        PollerHarness h = new PollerHarness();
        h.api().setPollResponse(pollResponse("late-job"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockPoll(entered, release);
        h.tickThroughCapture();
        Thread worker = new Thread(h.scheduler()::runAsyncTasks, "late-poll-stop");
        worker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        h.poller().stop();
        boolean busyAfterStop = h.poller().isBusy();
        release.countDown();
        PollerHarness.join(worker);
        h.runMainTasks();

        assertEquals(0, h.poller().lastSeenAt());
        assertNull(h.poller().projectId());
        assertNull(h.poller().manifest());
        assertNull(h.poller().info());
        assertNull(h.poller().lastError());
        assertTrue(h.runner().calls().isEmpty());
        assertTrue(h.tokenStore().read().isPresent());
        assertTrue(h.logMessages().isEmpty(), h.logMessages()::toString);
        assertTrue(busyAfterStop, "stop drained rather than merely fencing the accepted poll");
        assertFalse(h.poller().isBusy());
        h.assertNoTaskFailures();
    }

    @Test
    void lateUnauthorizedPollAfterStopDoesNotClearTokenOrLog() throws Exception {
        PollerHarness h = new PollerHarness();
        h.api().failPoll(new ApiException(401, "unauthorized", "late revocation"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockPoll(entered, release);
        h.tickThroughCapture();
        Thread worker = new Thread(h.scheduler()::runAsyncTasks, "late-unauthorized-poll");
        worker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        h.poller().stop();
        release.countDown();
        PollerHarness.join(worker);
        h.runMainTasks();

        assertTrue(h.tokenStore().read().isPresent(), "stale response cleared the token");
        assertNull(h.poller().lastError());
        assertTrue(h.logMessages().isEmpty(), h.logMessages()::toString);
        h.assertNoTaskFailures();
    }

    @Test
    void lateRelinkRequiredPollAfterStopDoesNotClearTokenOrLog() throws Exception {
        PollerHarness h = new PollerHarness();
        h.api().failPoll(new ApiException(410, "relink", "late relink"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockPoll(entered, release);
        h.tickThroughCapture();
        Thread worker = new Thread(h.scheduler()::runAsyncTasks, "late-relink-poll");
        worker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        h.poller().stop();
        release.countDown();
        PollerHarness.join(worker);
        h.runMainTasks();

        assertTrue(h.tokenStore().read().isPresent(), "stale relink response cleared the token");
        assertNull(h.poller().lastError());
        assertTrue(h.logMessages().isEmpty(), h.logMessages()::toString);
        h.assertNoTaskFailures();
    }

    @Test
    void closeIsIdempotentWaitsForHttpAndFencesLatePoll() throws Exception {
        PollerHarness h = new PollerHarness();
        h.api().setPollResponse(pollResponse("closed-job"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockPoll(entered, release);
        h.tickThroughCapture();
        Thread worker = new Thread(h.scheduler()::runAsyncTasks, "late-poll-close");
        worker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        CompletableFuture<Void> first = h.poller().close();
        CompletableFuture<Void> second = h.poller().close();
        assertSame(first, second);
        assertFalse(first.isDone(), "close completed while accepted HTTP was blocked");
        assertTrue(h.poller().isBusy());

        release.countDown();
        PollerHarness.join(worker);
        awaitDone(first);
        h.runMainTasks();

        assertEquals(0, h.poller().lastSeenAt());
        assertTrue(h.runner().calls().isEmpty());
        assertTrue(h.tokenStore().read().isPresent());
        assertTrue(h.logMessages().isEmpty());
        assertFalse(h.poller().isBusy());

        List<String> replies = new CopyOnWriteArrayList<>();
        h.poller().requestSync(replies::add);
        h.runDueTasks();
        assertEquals(1, h.api().pollCount());
        assertEquals(0, h.api().requestSyncCount());
        assertTrue(replies.isEmpty(), "call after close produced a callback");
        h.assertNoTaskFailures();
    }

    @Test
    void requestSyncIsBusyWorkAndCloseDrainsItWithoutLateReply() throws Exception {
        PollerHarness h = new PollerHarness();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.api().blockRequestSync(entered, release);
        List<String> replies = new CopyOnWriteArrayList<>();

        h.poller().requestSync(replies::add);
        assertTrue(h.poller().isBusy(), "scheduled requestSync capture was not busy");
        Thread worker = new Thread(h.scheduler()::runAsyncTasks, "blocked-request-sync");
        worker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        CompletableFuture<Void> close = h.poller().close();
        assertFalse(close.isDone());

        release.countDown();
        PollerHarness.join(worker);
        awaitDone(close);
        h.runMainTasks();

        assertEquals(1, h.api().requestSyncCount());
        assertTrue(replies.isEmpty(), "late requestSync reply ran after close");
        assertTrue(h.api().requestSyncMainFlags().stream().allMatch(flag -> !flag));
        assertFalse(h.poller().isBusy());
        h.assertNoTaskFailures();
    }

    @Test
    void realRunnerSerializesHandoffAndExposesBusyAndClosedBoundaries() throws Exception {
        JobRunnerHarness h = new JobRunnerHarness();
        RecordingRunner recording = new RecordingRunner(h.runner(), h.scheduler());
        PluginSettings settings = new PluginSettings(
                "https://api.example.test", "evoslabs", 5, 0L, 60_000L, true, "test-server");
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        Supplier<ApiTypes.ServerInfo> fingerprint = () -> {
            ApiTypes.ServerInfo info = new ApiTypes.ServerInfo();
            info.name = "test-server";
            info.mcVersion = "1.21";
            info.skriptVersion = "fake";
            info.pluginVersion = "test";
            info.addons = List.of();
            return info;
        };
        SyncPoller poller = new SyncPoller(
                h.scheduler(), () -> settings, h.tokenStore(), () -> h.api(), recording,
                fingerprint, logger, new Object(), System::currentTimeMillis);
        poller.start();
        h.api().enqueuePollResponse(pollResponse("job-1"));
        h.api().enqueuePollResponse(pollResponse("job-2"));
        h.api().enqueuePollResponse(pollResponse("job-3"));
        h.api().enqueuePollResponse(pollResponse("job-4"));

        pollSlice(h);
        h.runDueTasksConcurrently();
        assertEquals(1, h.bridge().requests().size());
        assertTrue(h.runner().isRunning());

        pollSlice(h);
        assertEquals(1, h.bridge().requests().size(), "handoff started before the active job terminated");
        pollSlice(h);
        assertEquals(1, h.bridge().requests().size());
        assertEquals(List.of(JobRunner.RunResult.ACCEPTED, JobRunner.RunResult.ACCEPTED,
                        JobRunner.RunResult.BUSY),
                recording.results());

        h.completeReloadSuccessfully();
        h.runMainTasks();
        assertEquals(0, h.postedResults().size());
        assertEquals(1, h.bridge().requests().size());
        h.runAsyncWorkerWithMainDrain();
        assertEquals(1, h.postedResults().size(), "first terminal POST did not precede handoff activation");
        assertEquals(1, h.bridge().requests().size(), "handoff reached Skript before the first POST");
        h.runDueTasksConcurrently();
        assertEquals(2, h.bridge().requests().size());

        CompletableFuture<Void> runnerClose = h.closeRunner();
        pollSlice(h);
        assertEquals(JobRunner.RunResult.CLOSED, recording.results().get(3));
        assertEquals(2, h.bridge().requests().size());
        assertTrue(recording.mainFlags().stream().allMatch(Boolean::booleanValue));
        assertEquals(1, recording.maxActiveCalls());

        h.completeReloadSuccessfully();
        h.runDueTasksConcurrently();
        awaitDone(runnerClose);
        assertEquals(2, h.postedResults().size());
        assertFalse(h.runner().isRunning());
        awaitDone(poller.close());
        h.assertNoTaskFailures();
    }

    @Test
    void manualSchedulerDistinguishesBeforeEnqueueFromQueueThenThrow() {
        PollerHarness.ManualScheduler scheduler = new PollerHarness.ManualScheduler();
        java.util.concurrent.atomic.AtomicInteger runs =
                new java.util.concurrent.atomic.AtomicInteger();

        scheduler.rejectMain(true);
        RuntimeException plainMain = assertThrows(RuntimeException.class,
                () -> scheduler.runOnMain(() -> runs.incrementAndGet()));
        assertFalse(scheduler.wasSubmitted(plainMain));
        assertFalse(scheduler.lastRejectionWasSubmitted());
        assertEquals(0, scheduler.pendingTaskCount());

        scheduler.rejectMain(false);
        scheduler.submitThenThrowMain(true);
        RuntimeException queuedMain = assertThrows(RuntimeException.class,
                () -> scheduler.runOnMain(() -> runs.incrementAndGet()));
        assertTrue(scheduler.wasSubmitted(queuedMain));
        assertTrue(scheduler.lastRejectionWasSubmitted());
        assertEquals(1, scheduler.pendingTaskCount());
        scheduler.runMainTasks();
        scheduler.runMainTasks();
        assertEquals(1, runs.get());
        scheduler.submitThenThrowMain(false);

        scheduler.rejectAsync(true);
        RuntimeException plainAsync = assertThrows(RuntimeException.class,
                () -> scheduler.runAsync(() -> runs.incrementAndGet()));
        assertFalse(scheduler.wasSubmitted(plainAsync));
        assertEquals(0, scheduler.pendingTaskCount());

        scheduler.rejectAsync(false);
        scheduler.submitThenThrowAsync(true);
        RuntimeException queuedAsync = assertThrows(RuntimeException.class,
                () -> scheduler.runAsync(() -> runs.incrementAndGet()));
        assertTrue(scheduler.wasSubmitted(queuedAsync));
        assertTrue(scheduler.lastRejectionWasSubmitted());
        assertEquals(1, scheduler.pendingTaskCount());
        scheduler.runAsyncTasks();
        scheduler.runAsyncTasks();
        assertEquals(2, runs.get());
        scheduler.submitThenThrowAsync(false);

        scheduler.rejectTimer(true);
        RuntimeException plainTimer = assertThrows(RuntimeException.class,
                () -> scheduler.runAsyncTimer(() -> runs.incrementAndGet(), 0L, 1_000L));
        assertFalse(scheduler.wasSubmitted(plainTimer));
        assertEquals(0, scheduler.activeTimerCount());
        assertEquals(5, scheduler.rejections());
    }

    @Test
    void queuedPollDispatchSurvivesOffMainQueueThenThrowExactlyOnce() throws Exception {
        PollerHarness h = new PollerHarness();
        h.api().setPollResponse(pollResponse("queued-job"));
        h.tickThroughCapture();
        h.scheduler().submitThenThrowMain(true);

        h.runAsyncTasks();
        boolean busyBeforeDrain = h.poller().isBusy();
        h.runMainTasks();
        h.runMainTasks();

        assertAll(
                () -> assertEquals(1, h.scheduler().rejections()),
                () -> assertTrue(h.scheduler().lastRejectionWasSubmitted()),
                () -> assertTrue(busyBeforeDrain,
                        "accepted queued dispatch was marked drained before its callback exited"),
                () -> assertNotEquals(0L, h.poller().lastSeenAt(),
                        "queued poll success was suppressed"),
                () -> assertEquals("project", h.poller().projectId()),
                () -> assertEquals(List.of("queued-job"),
                        h.runner().calls().stream().map(call -> call.jobId()).toList(),
                        "queued poll job dispatch was suppressed or duplicated"),
                () -> assertEquals(List.of(true),
                        h.runner().calls().stream().map(call -> call.main()).toList(),
                        "poll dispatch escaped the main scheduler slice"),
                () -> assertFalse(h.poller().isBusy())
        );
        h.runMainTasks();
        assertEquals(1, h.runner().calls().size());
        awaitDone(h.poller().close());
        h.assertNoTaskFailures();
    }

    @Test
    void queuedRequestSyncReplySurvivesOffMainQueueThenThrowExactlyOnce() throws Exception {
        PollerHarness h = new PollerHarness();
        List<String> replies = new CopyOnWriteArrayList<>();
        List<Boolean> replyMainFlags = new CopyOnWriteArrayList<>();
        h.poller().requestSync(reply -> {
            replyMainFlags.add(h.scheduler().isMainThread());
            replies.add(reply);
        });
        h.scheduler().submitThenThrowMain(true);

        h.runAsyncTasks();
        boolean busyBeforeDrain = h.poller().isBusy();
        h.runMainTasks();
        h.runMainTasks();

        assertAll(
                () -> assertEquals(1, h.scheduler().rejections()),
                () -> assertTrue(h.scheduler().lastRejectionWasSubmitted()),
                () -> assertTrue(busyBeforeDrain,
                        "accepted queued reply was marked drained before its callback exited"),
                () -> assertEquals(List.of("Sync queued. The plugin will pick it up on the next poll."),
                        replies, "queued requestSync reply was suppressed or duplicated"),
                () -> assertEquals(List.of(true), replyMainFlags,
                        "requestSync reply escaped the main scheduler slice"),
                () -> assertEquals(1, h.api().requestSyncCount()),
                () -> assertFalse(h.poller().isBusy())
        );
        h.runMainTasks();
        assertEquals(1, replies.size());
        awaitDone(h.poller().close());
        h.assertNoTaskFailures();
    }

    @Test
    void mainCloseFencesQueuedOrRejectedPollAndDrainsInBothModes() throws Exception {
        for (boolean queueThenThrow : List.of(false, true)) {
            PollerHarness h = new PollerHarness();
            h.api().setPollResponse(pollResponse("closed-" + queueThenThrow));
            h.tickThroughCapture();
            if (queueThenThrow) h.scheduler().submitThenThrowMain(true);
            else h.scheduler().rejectMain(true);

            h.runAsyncTasks();
            boolean busyBeforeClose = h.poller().isBusy();
            CompletableFuture<Void> close = h.poller().close();
            CompletableFuture<Void> repeated = h.poller().close();
            assertSame(close, repeated);
            awaitDone(close);
            h.runMainTasks();
            h.runMainTasks();

            assertAll(
                    () -> assertEquals(queueThenThrow, busyBeforeClose,
                            "busy accounting did not match submission metadata"),
                    () -> assertEquals(1, h.scheduler().rejections()),
                    () -> assertEquals(queueThenThrow, h.scheduler().lastRejectionWasSubmitted()),
                    () -> assertEquals(0L, h.poller().lastSeenAt(),
                            "main close allowed a late poll view mutation"),
                    () -> assertTrue(h.runner().calls().isEmpty(),
                            "main close allowed a late poll dispatch"),
                    () -> assertTrue(h.tokenStore().read().isPresent()),
                    () -> assertTrue(h.logMessages().isEmpty()),
                    () -> assertFalse(h.poller().isBusy(),
                            "close stranded accepted work in mode " + queueThenThrow)
            );
            h.assertNoTaskFailures();
        }
    }

    @Test
    void submitAsyncMainRejectionRunsHttpOnDaemonExactlyOnce() throws Exception {
        for (boolean queueThenThrow : List.of(false, true)) {
            PollerHarness h = new PollerHarness();
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            h.api().blockRequestSync(entered, release);
            if (queueThenThrow) h.scheduler().submitThenThrowAsync(true);
            else h.scheduler().rejectAsync(true);
            List<String> replies = new CopyOnWriteArrayList<>();

            h.poller().requestSync(replies::add);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(false), h.api().requestSyncMainFlags());
            assertEquals(1, h.api().requestSyncThreadNames().size());
            assertTrue(h.api().requestSyncThreadNames().get(0).startsWith("evoslabs-poller-http"));
            assertEquals(List.of(true), h.api().requestSyncDaemonFlags());
            assertTrue(h.poller().isBusy());

            CompletableFuture<Void> close = h.poller().close();
            assertFalse(close.isDone());
            release.countDown();
            awaitDone(close);
            h.runAsyncTasks();
            h.runMainTasks();
            h.runAsyncTasks();
            h.runMainTasks();

            assertEquals(1, h.api().requestSyncCount(),
                    "daemon fallback and queued stage both executed HTTP");
            assertEquals(1, h.api().requestSyncMainFlags().size());
            assertTrue(replies.isEmpty(), "closed requestSync produced a late reply");
            assertEquals(1, h.scheduler().rejections());
            assertEquals(queueThenThrow, h.scheduler().lastRejectionWasSubmitted());
            assertFalse(h.poller().isBusy());
            h.assertNoTaskFailures();
        }
    }

    private static void pollSlice(JobRunnerHarness h) {
        h.advanceTime(5_000L);
        h.runAsyncWorkerWithMainDrain();
        h.runAsyncWorkerWithMainDrain();
        h.runMainTasks();
    }

    private static ApiTypes.PollResponse pollResponse(String jobId) {
        ApiTypes.PollResponse response = new ApiTypes.PollResponse();
        response.projectId = "project";
        response.manifest = new ApiTypes.Manifest();
        if (jobId != null) {
            response.job = new ApiTypes.JobRef();
            response.job.id = jobId;
            response.job.requestedAt = 1L;
        }
        return response;
    }

    private static void awaitDone(CompletableFuture<?> future) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!future.isDone() && System.nanoTime() < deadline) Thread.sleep(5L);
        assertTrue(future.isDone(), "future did not complete within the deterministic test bound");
        future.get(5, TimeUnit.SECONDS);
    }

    private static final class RecordingRunner implements JobRunner {
        private final JobRunner delegate;
        private final PluginScheduler scheduler;
        private final List<RunResult> results = new CopyOnWriteArrayList<>();
        private final List<Boolean> mainFlags = new CopyOnWriteArrayList<>();
        private final java.util.concurrent.atomic.AtomicInteger active =
                new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicInteger maxActive =
                new java.util.concurrent.atomic.AtomicInteger();

        private RecordingRunner(JobRunner delegate, PluginScheduler scheduler) {
            this.delegate = delegate;
            this.scheduler = scheduler;
        }

        @Override
        public boolean isRunning() {
            return delegate.isRunning();
        }

        @Override
        public RunResult run(String projectId, ApiTypes.JobRef job, String token) {
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            mainFlags.add(scheduler.isMainThread());
            try {
                RunResult result = delegate.run(projectId, job, token);
                results.add(result);
                return result;
            } finally {
                active.decrementAndGet();
            }
        }

        @Override
        public CompletableFuture<Void> close() {
            return delegate.close();
        }

        private List<RunResult> results() {
            return List.copyOf(results);
        }

        private List<Boolean> mainFlags() {
            return List.copyOf(mainFlags);
        }

        private int maxActiveCalls() {
            return maxActive.get();
        }
    }
}
