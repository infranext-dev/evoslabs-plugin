package com.evoslabs.plugin;

import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.api.EvosApiClient;
import com.evoslabs.plugin.command.EvosCommand;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.LinkService;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.log.ConsoleCapture;
import com.evoslabs.plugin.skript.SkriptBridge;
import com.evoslabs.plugin.sync.JobRunner;
import com.evoslabs.plugin.sync.SyncJobRunner;
import com.evoslabs.plugin.sync.SyncStateStore;
import com.evoslabs.plugin.util.PluginScheduler;
import com.evoslabs.plugin.testutil.FakeSkriptBridge;
import com.evoslabs.plugin.testutil.PollerHarness;
import com.evoslabs.plugin.testutil.PollerHarness.ControllableApi;
import com.evoslabs.plugin.testutil.PollerHarness.FakeRunner;
import com.evoslabs.plugin.testutil.PollerHarness.ManualScheduler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class PluginLifecycleTest {

    @Test
    void idleReloadRetainsIdentitiesUpdatesSettingsAndReplacesOnlyApi() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        Object scheduler = f.lifecycle.scheduler();
        Object runner = f.lifecycle.runner();
        Object poller = f.lifecycle.poller();
        Object links = f.lifecycle.links();
        ControllableApi oldApi = f.currentApi();

        assertTrue(f.lifecycle.reload());

        assertSame(scheduler, f.lifecycle.scheduler());
        assertSame(runner, f.lifecycle.runner());
        assertSame(poller, f.lifecycle.poller());
        assertSame(links, f.lifecycle.links());
        assertSame(f.reloadedSettings, f.lifecycle.settings());
        assertEquals(1, f.settingsReloads.get());
        assertEquals(2, f.apis.size());
        assertNotSame(oldApi, f.currentApi());
        assertFalse(oldApi.isClosed(), "old API close was not asynchronous");
        assertEquals("Cannot reload while a sync or link operation is active.",
                EvosCommand.RELOAD_BUSY_MESSAGE);

        f.scheduler.runAsyncTasks();
        assertTrue(oldApi.isClosed());
        assertEquals(1, oldApi.closeCount());
        assertTrue(oldApi.closeMainFlags().stream().allMatch(flag -> !flag));
        assertFalse(f.currentApi().isClosed());

        f.advanceTime(5_000L);
        f.scheduler.runAsyncTasks();
        f.scheduler.runMainTasks();
        f.scheduler.runAsyncTasks();
        f.scheduler.runMainTasks();
        assertEquals(0, oldApi.pollCount());
        assertEquals(1, f.currentApi().pollCount(), "restarted poller did not use the new generation");
        assertTrue(f.fingerprintMainFlags.stream().allMatch(Boolean::booleanValue));
        assertTrue(f.currentApi().pollMainFlags().stream().allMatch(flag -> !flag));
        f.assertNoTaskFailures();
    }

    @Test
    void reloadRejectsRunnerBusySignalWithoutMutation() {
        LifecycleFixture f = new LifecycleFixture(false);
        f.fakeRunner.setRunning(true);
        f.assertReloadRejected("runner busy signal");
    }

    @Test
    void reloadRejectsRealRunnerDuringPreparation() throws Exception {
        LifecycleFixture f = new LifecycleFixture(true);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.currentApi().blockSnapshot(entered, release);
        f.claimRealJob("preparation");
        f.scheduler.runMainTasks();
        Thread worker = new Thread(f.scheduler::runAsyncTasks, "reload-reject-preparation");
        worker.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(f.realRunner.isRunning());
            f.assertReloadRejected("real runner preparation");
        } finally {
            release.countDown();
            PollerHarness.join(worker);
        }
        f.drainCurrent();
    }

    @Test
    void reloadRejectsRealRunnerActiveAndHandoff() throws Exception {
        LifecycleFixture f = new LifecycleFixture(true);
        f.startRealJob("active");
        f.assertReloadRejected("real runner active");

        assertEquals(JobRunner.RunResult.ACCEPTED, f.claimRealJob("handoff"));
        f.assertReloadRejected("real runner handoff");
        assertEquals(1, f.fakeBridge.requests().size());

        f.fakeBridge.completeReloadSuccessfully();
        f.drainCurrent();
        f.fakeBridge.completeReloadSuccessfully();
        f.drainCurrent();
        assertEquals(2, f.currentApi().postResultCount());
    }

    @Test
    void reloadRejectsRealRunnerDuringFinalization() throws Exception {
        LifecycleFixture f = new LifecycleFixture(true);
        f.startRealJob("finalization");
        f.fakeBridge.completeReloadSuccessfully();
        f.scheduler.runMainTasks();

        assertTrue(f.realRunner.isRunning());
        assertEquals(0, f.currentApi().postResultCount());
        f.assertReloadRejected("real runner finalization");
        f.drainCurrent();
        assertEquals(1, f.currentApi().postResultCount());
    }

    @Test
    void reloadRejectsRealRunnerWhileTerminalPostIsBlocked() throws Exception {
        LifecycleFixture f = new LifecycleFixture(true);
        f.startRealJob("posting");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.currentApi().blockPostResult(entered, release);
        f.fakeBridge.completeReloadSuccessfully();
        f.scheduler.runMainTasks();
        Thread worker = new Thread(f.scheduler::runAsyncTasks, "reload-reject-posting");
        worker.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(f.realRunner.isRunning(), "Task 7 running cleared before terminal POST exited");
            f.assertReloadRejected("real runner posting");
        } finally {
            release.countDown();
            PollerHarness.join(worker);
        }
        f.drainCurrent();
        assertEquals(1, f.currentApi().postResultCount());
        assertFalse(f.realRunner.isRunning());
    }

    @Test
    void reloadRejectsPollCaptureHttpAndPendingDispatch() throws Exception {
        LifecycleFixture capture = new LifecycleFixture(false);
        capture.advanceTime(5_000L);
        capture.scheduler.runAsyncTasks();
        assertTrue(capture.lifecycle.poller().isBusy());
        capture.assertReloadRejected("poll main capture");
        capture.drainCurrent();

        LifecycleFixture http = new LifecycleFixture(false);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        http.currentApi().blockPoll(entered, release);
        http.advanceTime(5_000L);
        http.scheduler.runAsyncTasks();
        http.scheduler.runMainTasks();
        Thread worker = new Thread(http.scheduler::runAsyncTasks, "reload-reject-poll-http");
        worker.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            http.assertReloadRejected("poll HTTP");
        } finally {
            release.countDown();
            PollerHarness.join(worker);
        }
        http.scheduler.runMainTasks();

        LifecycleFixture dispatch = new LifecycleFixture(false);
        dispatch.currentApi().setPollResponse(pollResponse("dispatch"));
        dispatch.advanceTime(5_000L);
        dispatch.scheduler.runAsyncTasks();
        dispatch.scheduler.runMainTasks();
        dispatch.scheduler.runAsyncTasks();
        assertTrue(dispatch.lifecycle.poller().isBusy());
        dispatch.assertReloadRejected("poll main dispatch");
        dispatch.scheduler.runMainTasks();
        assertEquals(1, dispatch.fakeRunner.calls().size());
        dispatch.assertNoTaskFailures();
    }

    @Test
    void reloadRejectsRequestSyncWithoutMutation() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.currentApi().blockRequestSync(entered, release);
        List<String> replies = new CopyOnWriteArrayList<>();
        f.lifecycle.poller().requestSync(replies::add);
        Thread worker = new Thread(f.scheduler::runAsyncTasks, "reload-reject-request-sync");
        worker.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            f.assertReloadRejected("requestSync HTTP");
        } finally {
            release.countDown();
            PollerHarness.join(worker);
        }
        f.assertReloadRejected("requestSync pending main reply");
        f.scheduler.runMainTasks();
        assertEquals(1, replies.size());
    }

    @Test
    void reloadRejectsLinkAndUnlinkWithoutMutation() throws Exception {
        LifecycleFixture link = new LifecycleFixture(false);
        CountDownLatch linkEntered = new CountDownLatch(1);
        CountDownLatch linkRelease = new CountDownLatch(1);
        link.currentApi().blockLink(linkEntered, linkRelease);
        link.lifecycle.links().link("code", ignored -> {}, ignored -> {});
        Thread linkWorker = new Thread(link.scheduler::runAsyncTasks, "reload-reject-link");
        linkWorker.start();
        try {
            assertTrue(linkEntered.await(5, TimeUnit.SECONDS));
            link.assertReloadRejected("link HTTP");
        } finally {
            linkRelease.countDown();
            PollerHarness.join(linkWorker);
        }
        link.assertReloadRejected("link pending main callback");
        link.scheduler.runMainTasks();

        LifecycleFixture unlink = new LifecycleFixture(false);
        CountDownLatch unlinkEntered = new CountDownLatch(1);
        CountDownLatch unlinkRelease = new CountDownLatch(1);
        unlink.currentApi().blockUnlink(unlinkEntered, unlinkRelease);
        unlink.lifecycle.links().unlink(ignored -> {});
        Thread unlinkWorker = new Thread(unlink.scheduler::runAsyncTasks, "reload-reject-unlink");
        unlinkWorker.start();
        try {
            assertTrue(unlinkEntered.await(5, TimeUnit.SECONDS));
            unlink.assertReloadRejected("unlink HTTP");
        } finally {
            unlinkRelease.countDown();
            PollerHarness.join(unlinkWorker);
        }
        unlink.assertReloadRejected("unlink pending main callback");
        unlink.scheduler.runMainTasks();
    }

    @Test
    void reloadTimerSubmissionFailureReturnsFalseWithoutMutation() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        PluginSettings previousSettings = f.lifecycle.settings();
        ControllableApi previousApi = f.currentApi();
        PluginScheduler.Handle previousTimer = f.scheduler.activeTimerHandles().get(0);
        f.scheduler.rejectTimer(true);
        boolean[] returned = {true};
        Throwable[] thrown = {null};
        try {
            returned[0] = f.lifecycle.reload();
        } catch (Throwable failure) {
            thrown[0] = failure;
        }

        assertAll(
                () -> assertNull(thrown[0],
                        "reload threw instead of returning false: " + thrown[0]),
                () -> assertFalse(returned[0], "timer rejection reported a successful reload"),
                () -> assertSame(previousSettings, f.lifecycle.settings(),
                        "timer rejection changed settings before restart succeeded"),
                () -> assertSame(previousApi, f.lifecycle.api(),
                        "timer rejection changed the current API before restart succeeded"),
                () -> assertFalse(previousApi.isClosed(),
                        "timer rejection closed the current API"),
                () -> assertEquals(List.of(previousTimer), f.scheduler.activeTimerHandles(),
                        "timer rejection canceled or replaced the accepted timer"),
                () -> assertEquals(0, f.scheduler.timerCancelAttempts(),
                        "timer rejection canceled old state before validating replacement")
        );

        ControllableApi unusedReplacement = f.apis.get(1);
        f.scheduler.rejectTimer(false);
        runAsyncWorker(f.scheduler, "unused-reload-api-close");
        assertTrue(unusedReplacement.isClosed(), "unused replacement API leaked");
        assertEquals(1, unusedReplacement.closeCount());
        assertTrue(unusedReplacement.closeMainFlags().stream().allMatch(flag -> !flag));
        f.advanceTime(5_000L);
        f.drainCurrent();
        assertEquals(1, previousApi.pollCount(),
                "previous timer did not remain accepting after rejected reload");
        assertEquals(0, unusedReplacement.pollCount(),
                "rejected reload activated the replacement generation");
        assertSame(previousApi, f.lifecycle.api());
        assertEquals(1, f.scheduler.rejections());
        f.assertNoTaskFailures();
    }

    @Test
    void reloadTimerCancelFailureRollsBackReplacementWithoutStranding() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        PluginSettings previousSettings = f.lifecycle.settings();
        ControllableApi previousApi = f.currentApi();
        PluginScheduler.Handle previousTimer = f.scheduler.activeTimerHandles().get(0);
        f.scheduler.failNextTimerCancel();
        boolean[] returned = {true};
        Throwable[] thrown = {null};
        try {
            returned[0] = f.lifecycle.reload();
        } catch (Throwable failure) {
            thrown[0] = failure;
        }

        assertAll(
                () -> assertNull(thrown[0],
                        "cancel failure escaped reload instead of rolling back: " + thrown[0]),
                () -> assertFalse(returned[0], "cancel failure reported a successful reload"),
                () -> assertSame(previousSettings, f.lifecycle.settings()),
                () -> assertSame(previousApi, f.lifecycle.api()),
                () -> assertFalse(previousApi.isClosed()),
                () -> assertEquals(List.of(previousTimer), f.scheduler.activeTimerHandles(),
                        "cancel failure stranded a replacement or canceled the old timer"),
                () -> assertEquals(2, f.scheduler.timerCancelAttempts(),
                        "replacement timer was not canceled after old-timer cancel failure")
        );

        ControllableApi unusedReplacement = f.apis.get(1);
        runAsyncWorker(f.scheduler, "cancel-rollback-api-close");
        assertTrue(unusedReplacement.isClosed(), "rolled-back replacement API leaked");
        assertEquals(1, unusedReplacement.closeCount());
        f.advanceTime(5_000L);
        f.drainCurrent();
        assertEquals(1, previousApi.pollCount(),
                "old timer did not remain accepting after cancel rollback");
        assertEquals(0, unusedReplacement.pollCount());
        assertSame(previousApi, f.lifecycle.api());
        assertEquals(0, f.scheduler.rejections());
        f.assertNoTaskFailures();
    }

    @Test
    void reloadSerializesClaimsPausedBetweenBusyCheckAndClientSwap() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        CountDownLatch reloadEntered = new CountDownLatch(1);
        CountDownLatch releaseReload = new CountDownLatch(1);
        f.reloadEntered = reloadEntered;
        f.releaseReload = releaseReload;
        ControllableApi oldApi = f.currentApi();
        Object runnerIdentity = f.lifecycle.runner();
        Object pollerIdentity = f.lifecycle.poller();
        Object linkIdentity = f.lifecycle.links();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        CountDownLatch claimsStarted = new CountDownLatch(3);
        List<Thread> claimants = new CopyOnWriteArrayList<>();

        Thread controller = new Thread(() -> {
            try {
                PollerHarness.await(reloadEntered);
                Thread poll = new Thread(() -> {
                    claimsStarted.countDown();
                    f.scheduler.runAsyncTasks();
                }, "claim-poll-during-reload");
                Thread link = new Thread(() -> {
                    claimsStarted.countDown();
                    f.lifecycle.links().link("code", ignored -> {}, ignored -> {});
                }, "claim-link-during-reload");
                Thread runner = new Thread(() -> {
                    claimsStarted.countDown();
                    f.lifecycle.runner().run("project", job("during-reload"), "token");
                }, "claim-runner-during-reload");
                claimants.add(poll);
                claimants.add(link);
                claimants.add(runner);
                f.advanceTime(5_000L);
                poll.start();
                link.start();
                runner.start();
                PollerHarness.await(claimsStarted);
                awaitBlocked(poll, link, runner);
            } catch (Throwable throwable) {
                failures.add(throwable);
            } finally {
                releaseReload.countDown();
            }
        }, "reload-race-controller");
        controller.start();

        assertTrue(f.lifecycle.reload(), "idle reload lost the serialization race");
        PollerHarness.join(controller);
        for (Thread claimant : claimants) PollerHarness.join(claimant);
        if (!failures.isEmpty()) throw new AssertionError(failures.get(0));

        assertSame(f.reloadedSettings, f.lifecycle.settings());
        assertEquals(2, f.apis.size());
        ControllableApi newApi = f.currentApi();
        f.drainCurrent();
        assertEquals(0, oldApi.pollCount(), "new poll used the old API generation");
        assertEquals(0, oldApi.linkCount(), "new link used the old API generation");
        assertEquals(1, newApi.pollCount());
        assertEquals(1, newApi.linkCount());
        assertEquals(1, f.fakeRunner.calls().size());
        assertSame(runnerIdentity, f.lifecycle.runner());
        assertSame(pollerIdentity, f.lifecycle.poller());
        assertSame(linkIdentity, f.lifecycle.links());
        f.scheduler.runAsyncTasks();
        assertTrue(oldApi.isClosed());
        assertEquals(1, oldApi.closeCount());
        f.assertNoTaskFailures();
    }

    @Test
    void linkCloseRejectsScheduledCaptureWithoutApiTokenOrCallbackEffects() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        List<String> callbacks = new CopyOnWriteArrayList<>();
        Thread caller = new Thread(() -> f.lifecycle.links().link(
                "code", callbacks::add, result -> callbacks.add("success")),
                "scheduled-link-caller");
        caller.start();
        PollerHarness.join(caller);
        boolean busyBeforeClose = f.lifecycle.links().isBusy();
        CompletableFuture<Void> close = f.lifecycle.links().close();
        CompletableFuture<Void> repeated = f.lifecycle.links().close();
        f.drainCurrent();

        assertEquals(0, f.currentApi().linkCount(), "closed scheduled capture reached HTTP");
        assertEquals("token", f.tokenStore.read().orElseThrow());
        assertTrue(callbacks.isEmpty());
        assertTrue(busyBeforeClose, "scheduled capture was not included in isBusy");
        assertSame(close, repeated);
        awaitDone(close);
        f.assertNoTaskFailures();
    }

    @Test
    void linkCloseDrainsInflightSuccessAndFailureWithoutLateEffects() throws Exception {
        for (boolean failure : List.of(false, true)) {
            LifecycleFixture f = new LifecycleFixture(false);
            if (failure) f.currentApi().failLink(new ApiException(500, "failure", "late-link"));
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            f.currentApi().blockLink(entered, release);
            List<String> callbacks = new CopyOnWriteArrayList<>();
            f.lifecycle.links().link("code", callbacks::add, result -> callbacks.add("success"));
            Thread worker = new Thread(f.scheduler::runAsyncTasks, "close-link-http");
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            CompletableFuture<Void> close = f.lifecycle.links().close();
            CompletableFuture<Void> repeated = f.lifecycle.links().close();
            boolean doneBeforeHttpExit = close.isDone();
            release.countDown();
            PollerHarness.join(worker);
            f.scheduler.runMainTasks();

            assertEquals(1, f.currentApi().linkAttempts());
            assertEquals("token", f.tokenStore.read().orElseThrow());
            assertTrue(callbacks.isEmpty(), "late link completion invoked a callback");
            assertNull(f.lifecycle.poller().projectId());
            assertFalse(doneBeforeHttpExit, "link close did not wait for accepted HTTP");
            assertSame(close, repeated);
            awaitDone(close);
            assertFalse(f.lifecycle.links().isBusy());

            f.lifecycle.links().link("code", callbacks::add, result -> callbacks.add("success"));
            f.lifecycle.links().unlink(callbacks::add);
            f.drainCurrent();
            assertEquals(1, f.currentApi().linkAttempts());
            assertEquals(0, f.currentApi().unlinkCount());
            assertTrue(callbacks.isEmpty());
            f.assertNoTaskFailures();
        }
    }

    @Test
    void unlinkCloseWaitsForHttpAndFencesTokenViewAndReply() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.currentApi().blockUnlink(entered, release);
        List<String> replies = new CopyOnWriteArrayList<>();
        f.lifecycle.links().unlink(replies::add);
        Thread worker = new Thread(f.scheduler::runAsyncTasks, "close-unlink-http");
        worker.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        CompletableFuture<Void> close = f.lifecycle.links().close();
        CompletableFuture<Void> repeated = f.lifecycle.links().close();
        boolean doneBeforeHttpExit = close.isDone();
        release.countDown();
        PollerHarness.join(worker);
        f.scheduler.runMainTasks();

        assertEquals(1, f.currentApi().unlinkCount());
        assertEquals("token", f.tokenStore.read().orElseThrow(), "late unlink cleared the token");
        assertTrue(replies.isEmpty());
        assertNull(f.lifecycle.poller().projectId());
        assertFalse(doneBeforeHttpExit, "unlink close completed before accepted HTTP exited");
        assertSame(close, repeated);
        awaitDone(close);
        assertFalse(f.lifecycle.links().isBusy());
        f.assertNoTaskFailures();
    }

    @Test
    void unlinkCloseRejectsScheduledCaptureWithoutApiTokenOrReplyEffects() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        List<String> replies = new CopyOnWriteArrayList<>();
        Thread caller = new Thread(() -> f.lifecycle.links().unlink(replies::add),
                "scheduled-unlink-caller");
        caller.start();
        PollerHarness.join(caller);
        boolean busyBeforeClose = f.lifecycle.links().isBusy();
        CompletableFuture<Void> close = f.lifecycle.links().close();
        CompletableFuture<Void> repeated = f.lifecycle.links().close();
        f.drainCurrent();

        assertEquals(0, f.currentApi().unlinkCount(), "closed scheduled unlink reached HTTP");
        assertEquals("token", f.tokenStore.read().orElseThrow());
        assertTrue(replies.isEmpty());
        assertTrue(busyBeforeClose, "scheduled unlink capture was not included in isBusy");
        assertSame(close, repeated);
        awaitDone(close);
        f.assertNoTaskFailures();
    }

    @Test
    void queuedLinkCompletionWritesTokenResetsViewAndSucceedsOnceOnMain() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        f.advanceTime(5_000L);
        f.drainCurrent();
        assertNotEquals(0L, f.lifecycle.poller().lastSeenAt());
        List<String> callbacks = new CopyOnWriteArrayList<>();
        List<Boolean> callbackMainFlags = new CopyOnWriteArrayList<>();
        List<String> tokensAtCallback = new CopyOnWriteArrayList<>();
        List<Long> viewsAtCallback = new CopyOnWriteArrayList<>();

        f.lifecycle.links().link("code", failure -> {
            callbackMainFlags.add(f.scheduler.isMainThread());
            callbacks.add("failure:" + failure);
        }, result -> {
            callbackMainFlags.add(f.scheduler.isMainThread());
            tokensAtCallback.add(f.tokenStore.read().orElse(null));
            viewsAtCallback.add(f.lifecycle.poller().lastSeenAt());
            callbacks.add("success:" + result.projectName());
        });
        f.scheduler.submitThenThrowMain(true);
        runAsyncWorker(f.scheduler, "queued-link-completion");
        boolean busyBeforeDrain = f.lifecycle.links().isBusy();
        f.scheduler.runMainTasks();
        f.scheduler.runMainTasks();

        assertAll(
                () -> assertEquals(1, f.scheduler.rejections()),
                () -> assertTrue(f.scheduler.lastRejectionWasSubmitted()),
                () -> assertTrue(busyBeforeDrain,
                        "accepted link completion was marked drained before callback exit"),
                () -> assertEquals("fake-token", f.tokenStore.read().orElse(null),
                        "queued link token write was suppressed"),
                () -> assertEquals(0L, f.lifecycle.poller().lastSeenAt(),
                        "queued link view reset was suppressed"),
                () -> assertNull(f.lifecycle.poller().projectId()),
                () -> assertEquals(List.of("success:project"), callbacks,
                        "queued link success was suppressed or duplicated"),
                () -> assertEquals(List.of(true), callbackMainFlags,
                        "link callback escaped the main scheduler slice"),
                () -> assertEquals(List.of("fake-token"), tokensAtCallback,
                        "token write did not precede the main success callback"),
                () -> assertEquals(List.of(0L), viewsAtCallback,
                        "view reset did not precede the main success callback"),
                () -> assertEquals(1, f.currentApi().linkAttempts()),
                () -> assertFalse(f.lifecycle.links().isBusy())
        );
        f.scheduler.runMainTasks();
        assertEquals(1, callbacks.size());
        assertEquals("fake-token", f.tokenStore.read().orElse(null));
        f.assertNoTaskFailures();
    }

    @Test
    void queuedUnlinkReplyClearsTokenResetsViewAndRepliesOnceOnMain() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        f.advanceTime(5_000L);
        f.drainCurrent();
        assertNotEquals(0L, f.lifecycle.poller().lastSeenAt());
        List<String> replies = new CopyOnWriteArrayList<>();
        List<Boolean> replyMainFlags = new CopyOnWriteArrayList<>();

        f.lifecycle.links().unlink(reply -> {
            replyMainFlags.add(f.scheduler.isMainThread());
            replies.add(reply);
        });
        f.scheduler.submitThenThrowMain(true);
        runAsyncWorker(f.scheduler, "queued-unlink-completion");
        boolean busyBeforeDrain = f.lifecycle.links().isBusy();
        f.scheduler.runMainTasks();
        f.scheduler.runMainTasks();

        assertAll(
                () -> assertEquals(1, f.scheduler.rejections()),
                () -> assertTrue(f.scheduler.lastRejectionWasSubmitted()),
                () -> assertTrue(busyBeforeDrain,
                        "accepted unlink reply was marked drained before callback exit"),
                () -> assertTrue(f.tokenStore.read().isEmpty(),
                        "queued unlink token clear was suppressed"),
                () -> assertEquals(0L, f.lifecycle.poller().lastSeenAt(),
                        "queued unlink view reset was suppressed"),
                () -> assertEquals(List.of(
                        "Server unlinked. Scripts already on disk are left in place."), replies,
                        "queued unlink reply was suppressed or duplicated"),
                () -> assertEquals(List.of(true), replyMainFlags,
                        "unlink reply escaped the main scheduler slice"),
                () -> assertEquals(1, f.currentApi().unlinkCount()),
                () -> assertFalse(f.lifecycle.links().isBusy())
        );
        f.scheduler.runMainTasks();
        assertEquals(1, replies.size());
        assertTrue(f.tokenStore.read().isEmpty());
        f.assertNoTaskFailures();
    }

    @Test
    void linkCloseFencesQueuedOrRejectedCompletionAndDrainsInBothModes() throws Exception {
        for (boolean queueThenThrow : List.of(false, true)) {
            LifecycleFixture f = new LifecycleFixture(false);
            f.advanceTime(5_000L);
            f.drainCurrent();
            assertNotEquals(0L, f.lifecycle.poller().lastSeenAt());
            List<String> callbacks = new CopyOnWriteArrayList<>();
            f.lifecycle.links().link("code", callbacks::add,
                    result -> callbacks.add("success"));
            if (queueThenThrow) f.scheduler.submitThenThrowMain(true);
            else f.scheduler.rejectMain(true);

            runAsyncWorker(f.scheduler, "close-link-rejection-" + queueThenThrow);
            boolean busyBeforeClose = f.lifecycle.links().isBusy();
            CompletableFuture<Void> close = f.lifecycle.links().close();
            CompletableFuture<Void> repeated = f.lifecycle.links().close();
            assertSame(close, repeated);
            awaitDone(close);
            f.scheduler.runMainTasks();
            f.scheduler.runMainTasks();

            assertAll(
                    () -> assertEquals(queueThenThrow, busyBeforeClose,
                            "link busy accounting did not match submission metadata"),
                    () -> assertEquals(1, f.scheduler.rejections()),
                    () -> assertEquals(queueThenThrow, f.scheduler.lastRejectionWasSubmitted()),
                    () -> assertEquals("token", f.tokenStore.read().orElse(null),
                            "main close allowed a late link token write"),
                    () -> assertNotEquals(0L, f.lifecycle.poller().lastSeenAt(),
                            "main close allowed a late link view reset"),
                    () -> assertTrue(callbacks.isEmpty(),
                            "main close allowed a late link callback"),
                    () -> assertEquals(1, f.currentApi().linkAttempts()),
                    () -> assertFalse(f.lifecycle.links().isBusy(),
                            "link close stranded work in mode " + queueThenThrow)
            );
            f.assertNoTaskFailures();
        }
    }

    @Test
    void lifecycleCloseOrdersApiAfterAllDrainsAndNeverClosesApiOnMain() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        f.fakeRunner.autoCompleteClose(false);
        CountDownLatch pollEntered = new CountDownLatch(1);
        CountDownLatch pollRelease = new CountDownLatch(1);
        CountDownLatch linkEntered = new CountDownLatch(1);
        CountDownLatch linkRelease = new CountDownLatch(1);
        CountDownLatch apiEntered = new CountDownLatch(1);
        CountDownLatch apiRelease = new CountDownLatch(1);
        f.currentApi().blockPoll(pollEntered, pollRelease);
        f.currentApi().blockLink(linkEntered, linkRelease);
        f.currentApi().blockClose(apiEntered, apiRelease);

        f.advanceTime(5_000L);
        f.scheduler.runAsyncTasks();
        f.scheduler.runMainTasks();
        f.lifecycle.links().link("code", ignored -> {}, ignored -> {});
        Thread pollWorker = new Thread(f.scheduler::runAsyncTasks, "lifecycle-close-poll");
        Thread linkWorker = new Thread(f.scheduler::runAsyncTasks, "lifecycle-close-link");
        pollWorker.start();
        linkWorker.start();
        assertTrue(pollEntered.await(5, TimeUnit.SECONDS));
        assertTrue(linkEntered.await(5, TimeUnit.SECONDS));

        CompletableFuture<Void> close = f.lifecycle.close();
        assertSame(close, f.lifecycle.close());
        assertFalse(close.isDone(), "main close blocked or completed before drains");
        assertEquals(0, f.currentApi().closeCount());

        pollRelease.countDown();
        linkRelease.countDown();
        PollerHarness.join(pollWorker);
        PollerHarness.join(linkWorker);
        assertEquals(0, f.currentApi().closeCount(), "API closed before runner drain");
        f.fakeRunner.completeClose();
        f.scheduler.runMainTasks();

        Thread apiWorker = new Thread(f.scheduler::runAsyncTasks, "lifecycle-api-close");
        apiWorker.start();
        assertTrue(apiEntered.await(5, TimeUnit.SECONDS));
        assertFalse(close.isDone(), "lifecycle completed before API close exited");
        assertTrue(f.currentApi().closeMainFlags().stream().allMatch(flag -> !flag));
        apiRelease.countDown();
        PollerHarness.join(apiWorker);
        awaitDone(close);
        assertEquals(1, f.currentApi().closeCount());
        assertSame(close, f.lifecycle.close());
        assertEquals(1, f.currentApi().closeCount(), "repeated close closed the API twice");
        f.assertNoTaskFailures();
    }

    @Test
    void rejectingSchedulerShutdownStopsRetentionAndLateTerminationPostsExactlyOnce() throws Exception {
        LifecycleFixture f = new LifecycleFixture(true, true);
        f.startModernJob("live-shutdown");
        f.scheduler.rejectMain(true);

        CompletableFuture<Void> close = f.lifecycle.close();
        CompletableFuture<Void> repeated = f.lifecycle.close();
        assertEquals(1, f.modernAccess.stopCount.get(), "main close leaked retention");
        assertTrue(f.modernAccess.retentionStopped);
        assertTrue(f.modernAccess.stopMainFlags.stream().allMatch(Boolean::booleanValue));
        assertTrue(f.modernAccess.offMainCalls.isEmpty(), f.modernAccess.offMainCalls::toString);
        assertSame(close, repeated);
        assertFalse(close.isDone(), "live Skript work received an early lifecycle result");
        assertEquals(0, f.currentApi().postResultCount());
        assertTrue(f.realRunner.isRunning());

        Thread termination = new Thread(() -> f.modernAccess.load.complete(null),
                "late-skript-termination");
        termination.start();
        PollerHarness.join(termination);
        assertEquals(0, f.currentApi().postResultCount(),
                "late rejection posted before the asynchronous finalizer was driven");
        assertTrue(f.modernAccess.offMainCalls.isEmpty(), f.modernAccess.offMainCalls::toString);
        assertEquals(1, f.modernAccess.stopCount.get());

        f.drainCurrent();
        awaitDone(close);
        assertEquals(1, f.currentApi().postResultCount());
        assertEquals(1, f.currentApi().closeCount());
        assertTrue(f.currentApi().closeMainFlags().stream().allMatch(flag -> !flag));
        assertTrue(f.modernAccess.offMainCalls.isEmpty(), f.modernAccess.offMainCalls::toString);
        assertEquals(1, f.modernAccess.stopCount.get());

        assertSame(close, f.lifecycle.close());
        assertEquals(1, f.currentApi().postResultCount());
        assertEquals(1, f.currentApi().closeCount());
        f.assertNoTaskFailures();
    }

    @Test
    void repeatedMainCloseAfterRejectedTerminationDrainsCleanupSynchronously() throws Exception {
        LifecycleFixture f = new LifecycleFixture(true, true);
        f.startModernJob("deferred-cleanup");
        f.scheduler.rejectMain(true);
        Thread termination = new Thread(() -> f.modernAccess.load.complete(null),
                "rejected-late-termination");
        termination.start();
        PollerHarness.join(termination);
        assertEquals(0, f.currentApi().postResultCount());
        assertTrue(f.modernAccess.offMainCalls.isEmpty(), f.modernAccess.offMainCalls::toString);
        assertEquals(0, f.modernAccess.stopCount.get());

        CompletableFuture<Void> close = f.lifecycle.close();

        assertEquals(1, f.modernAccess.getLogMainFlags.size(),
                "deferred getLog was not drained before main close returned");
        assertEquals(1, f.modernAccess.logAllMainFlags.size(),
                "deferred logAll was not drained before main close returned");
        assertEquals(1, f.modernAccess.stopCount.get());
        assertTrue(f.modernAccess.getLogMainFlags.stream().allMatch(Boolean::booleanValue));
        assertTrue(f.modernAccess.logAllMainFlags.stream().allMatch(Boolean::booleanValue));
        assertTrue(f.modernAccess.stopMainFlags.stream().allMatch(Boolean::booleanValue));
        assertTrue(f.modernAccess.retentionStopped);
        assertEquals(0, f.currentApi().postResultCount(),
                "main close performed asynchronous POST inline");
        assertTrue(f.modernAccess.offMainCalls.isEmpty(), f.modernAccess.offMainCalls::toString);

        assertSame(close, f.lifecycle.close());
        assertEquals(1, f.modernAccess.getLogMainFlags.size());
        assertEquals(1, f.modernAccess.logAllMainFlags.size());
        assertEquals(1, f.modernAccess.stopCount.get());
        f.drainCurrent();
        awaitDone(close);
        assertEquals(1, f.currentApi().postResultCount());
        assertEquals(1, f.currentApi().closeCount());
        assertTrue(f.modernAccess.offMainCalls.isEmpty(), f.modernAccess.offMainCalls::toString);
        f.assertNoTaskFailures();
    }

    @Test
    void linkSubmitAsyncMainRejectionRunsHttpOnDaemonExactlyOnce() throws Exception {
        for (boolean queueThenThrow : List.of(false, true)) {
            LifecycleFixture f = new LifecycleFixture(false);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            f.currentApi().blockLink(entered, release);
            if (queueThenThrow) f.scheduler.submitThenThrowAsync(true);
            else f.scheduler.rejectAsync(true);
            List<String> callbacks = new CopyOnWriteArrayList<>();

            f.lifecycle.links().link("code", callbacks::add,
                    result -> callbacks.add("success"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(false), f.currentApi().linkMainFlags());
            assertEquals(1, f.currentApi().linkThreadNames().size());
            assertTrue(f.currentApi().linkThreadNames().get(0).startsWith("evoslabs-link-http"));
            assertEquals(List.of(true), f.currentApi().linkDaemonFlags());
            assertTrue(f.lifecycle.links().isBusy());

            CompletableFuture<Void> close = f.lifecycle.links().close();
            assertFalse(close.isDone());
            release.countDown();
            awaitDone(close);
            f.scheduler.runAsyncTasks();
            f.scheduler.runMainTasks();
            f.scheduler.runAsyncTasks();
            f.scheduler.runMainTasks();

            assertEquals(1, f.currentApi().linkAttempts(),
                    "daemon fallback and queued stage both executed link HTTP");
            assertEquals(1, f.currentApi().linkMainFlags().size());
            assertTrue(callbacks.isEmpty(), "closed link produced a late callback");
            assertEquals("token", f.tokenStore.read().orElse(null));
            assertEquals(1, f.scheduler.rejections());
            assertEquals(queueThenThrow, f.scheduler.lastRejectionWasSubmitted());
            assertFalse(f.lifecycle.links().isBusy());
            f.assertNoTaskFailures();
        }
    }

    @Test
    void lifecycleExecuteAsyncRejectionClosesApiOffMainAndCompletesAfterCallback()
            throws Exception {
        for (boolean queueThenThrow : List.of(false, true)) {
            LifecycleFixture f = new LifecycleFixture(false);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            f.currentApi().blockClose(entered, release);
            if (queueThenThrow) f.scheduler.submitThenThrowAsync(true);
            else f.scheduler.rejectAsync(true);

            CompletableFuture<Void> close = f.lifecycle.close();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertFalse(close.isDone(), "lifecycle completed before API close callback exited");
            assertEquals(1, f.currentApi().closeCount());
            assertEquals(List.of(false), f.currentApi().closeMainFlags());
            assertEquals(1, f.currentApi().closeThreadNames().size());
            assertTrue(f.currentApi().closeThreadNames().get(0).startsWith("evoslabs-api-close"));
            assertEquals(List.of(true), f.currentApi().closeDaemonFlags());

            release.countDown();
            awaitDone(close);
            f.scheduler.runAsyncTasks();
            f.scheduler.runMainTasks();
            f.scheduler.runAsyncTasks();
            f.scheduler.runMainTasks();

            assertEquals(1, f.currentApi().closeCount(),
                    "daemon fallback and queued stage both closed the API");
            assertEquals(1, f.currentApi().closeMainFlags().size());
            assertEquals(1, f.scheduler.rejections());
            assertEquals(queueThenThrow, f.scheduler.lastRejectionWasSubmitted());
            assertSame(close, f.lifecycle.close());
            assertEquals(1, f.currentApi().closeCount());
            f.assertNoTaskFailures();
        }
    }

    @Test
    void lifecycleReloadAndCloseRejectOffMainInitiation() throws Exception {
        LifecycleFixture f = new LifecycleFixture(false);
        PluginSettings settings = f.lifecycle.settings();
        EvosApiClient api = f.lifecycle.api();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        Thread worker = new Thread(() -> {
            try {
                f.lifecycle.reload();
                failures.add(new AssertionError("off-main reload was accepted"));
            } catch (Throwable throwable) {
                failures.add(throwable);
            }
            try {
                f.lifecycle.close();
                failures.add(new AssertionError("off-main close was accepted"));
            } catch (Throwable throwable) {
                failures.add(throwable);
            }
        }, "off-main-lifecycle-initiation");
        worker.start();
        PollerHarness.join(worker);

        assertEquals(2, failures.size());
        assertTrue(failures.get(0) instanceof IllegalStateException, failures.get(0)::toString);
        assertTrue(failures.get(1) instanceof IllegalStateException, failures.get(1)::toString);
        assertSame(settings, f.lifecycle.settings());
        assertSame(api, f.lifecycle.api());
        assertEquals(0, f.settingsReloads.get());
        assertEquals(0, f.currentApi().closeCount());
    }

    private static ApiTypes.PollResponse pollResponse(String jobId) {
        ApiTypes.PollResponse response = new ApiTypes.PollResponse();
        response.projectId = "project";
        response.manifest = new ApiTypes.Manifest();
        response.job = job(jobId);
        return response;
    }

    private static ApiTypes.JobRef job(String id) {
        ApiTypes.JobRef job = new ApiTypes.JobRef();
        job.id = id;
        job.requestedAt = 1L;
        return job;
    }

    private static void awaitBlocked(Thread... threads) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            boolean allBlocked = true;
            for (Thread thread : threads) {
                if (thread.getState() != Thread.State.BLOCKED) allBlocked = false;
            }
            if (allBlocked) return;
            Thread.sleep(5L);
        }
        throw new AssertionError("claimants did not block on the lifecycle claim lock");
    }

    private static void awaitDone(CompletableFuture<?> future) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!future.isDone() && System.nanoTime() < deadline) Thread.sleep(5L);
        assertTrue(future.isDone(), "future did not complete within the test bound");
        future.get(5, TimeUnit.SECONDS);
    }

    private static void runAsyncWorker(ManualScheduler scheduler, String name) {
        Thread worker = new Thread(scheduler::runAsyncTasks, name);
        worker.start();
        PollerHarness.join(worker);
    }

    private static final class LifecycleFixture {
        private final Path temp;
        private final ManualScheduler scheduler = new ManualScheduler();
        private final ServerTokenStore tokenStore;
        private final SyncStateStore stateStore;
        private final List<ControllableApi> apis = new CopyOnWriteArrayList<>();
        private final AtomicInteger settingsReloads = new AtomicInteger();
        private final List<Boolean> fingerprintMainFlags = new CopyOnWriteArrayList<>();
        private final Logger logger = Logger.getAnonymousLogger();
        private final PluginSettings initialSettings = new PluginSettings(
                "https://one.example.test", "evoslabs", 5, 0L, 60_000L, true, "test-server");
        private final PluginSettings reloadedSettings = new PluginSettings(
                "https://two.example.test", "evoslabs", 5, 0L, 60_000L, true, "reloaded-server");
        private volatile CountDownLatch reloadEntered;
        private volatile CountDownLatch releaseReload;
        private FakeRunner fakeRunner;
        private SyncJobRunner realRunner;
        private FakeSkriptBridge fakeBridge;
        private SkriptBridge bridge;
        private ModernAccess modernAccess;
        private PluginLifecycle lifecycle;

        private LifecycleFixture(boolean useRealRunner) {
            this(useRealRunner, false);
        }

        private LifecycleFixture(boolean useRealRunner, boolean useModernBridge) {
            try {
                temp = Files.createTempDirectory("evoslabs-lifecycle-test");
                tokenStore = new ServerTokenStore(temp);
                tokenStore.write("token");
                stateStore = new SyncStateStore(temp);
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
            logger.setUseParentHandlers(false);
            if (useRealRunner && useModernBridge) {
                modernAccess = new ModernAccess();
                bridge = modernAccess.createBridge();
            } else if (useRealRunner) {
                fakeBridge = new FakeSkriptBridge(temp, true);
                bridge = fakeBridge;
            }

            PluginLifecycle.RunnerFactory runnerFactory = (
                    scheduler, settings, tokens, states, api, backupRoot) -> {
                if (!useRealRunner) {
                    fakeRunner = new FakeRunner(LifecycleFixture.this.scheduler);
                    return fakeRunner;
                }
                realRunner = new SyncJobRunner(
                        null,
                        scheduler,
                        settings,
                        tokens,
                        states,
                        api,
                        backupRoot,
                        LifecycleFixture.this.scheduler.clock(),
                        current -> new SyncJobRunner.BridgeSession(bridge, temp),
                        this::captureFingerprint,
                        () -> new ConsoleCapture(logger),
                        logger
                );
                return realRunner;
            };

            lifecycle = new PluginLifecycle(
                    initialSettings,
                    this::reloadSettings,
                    settings -> {
                        ControllableApi api = new ControllableApi(scheduler);
                        configureProject(api);
                        apis.add(api);
                        return api;
                    },
                    tokenStore,
                    stateStore,
                    temp.resolve("backups"),
                    "test",
                    logger,
                    () -> scheduler,
                    runnerFactory,
                    (settings, version) -> captureFingerprint(),
                    scheduler.clock()::millis
            );
            lifecycle.start();
        }

        private PluginSettings reloadSettings() {
            settingsReloads.incrementAndGet();
            CountDownLatch entered = reloadEntered;
            CountDownLatch release = releaseReload;
            if (entered != null) entered.countDown();
            if (release != null) PollerHarness.await(release);
            return reloadedSettings;
        }

        private ApiTypes.ServerInfo captureFingerprint() {
            fingerprintMainFlags.add(scheduler.isMainThread());
            ApiTypes.ServerInfo info = new ApiTypes.ServerInfo();
            info.name = "test-server";
            info.fork = "test";
            info.mcVersion = "1.21";
            info.skriptVersion = "fake";
            info.pluginVersion = "test";
            info.addons = List.of();
            return info;
        }

        private static void configureProject(ControllableApi api) {
            ApiTypes.Snapshot snapshot = new ApiTypes.Snapshot();
            snapshot.snapshotId = "snapshot";
            snapshot.manifest = new ApiTypes.Manifest();
            ApiTypes.FileEntry entry = new ApiTypes.FileEntry();
            entry.path = "scripts/hello.sk";
            entry.sha256 = "hash-1";
            entry.size = 1L;
            entry.revision = 1;
            snapshot.files = new ArrayList<>();
            snapshot.files.add(entry);
            api.setSnapshot(snapshot);
            ApiTypes.FileContent content = new ApiTypes.FileContent();
            content.path = entry.path;
            content.sha256 = entry.sha256;
            content.content = "x";
            content.revision = 1;
            api.setFiles(List.of(content));
        }

        private ControllableApi currentApi() {
            return apis.get(apis.size() - 1);
        }

        private void advanceTime(long millis) {
            scheduler.advanceTime(millis);
        }

        private JobRunner.RunResult claimRealJob(String id) {
            return lifecycle.runner().run("project", job(id), "token");
        }

        private void startRealJob(String id) {
            assertEquals(JobRunner.RunResult.ACCEPTED, claimRealJob(id));
            for (int slice = 0; slice < 40 && fakeBridge.requests().isEmpty(); slice++) {
                drainSlice();
            }
            assertEquals(1, fakeBridge.requests().size(), "real runner did not reach reload");
        }

        private void startModernJob(String id) {
            assertEquals(JobRunner.RunResult.ACCEPTED, claimRealJob(id));
            for (int slice = 0; slice < 40 && modernAccess.loadCalls.get() == 0; slice++) {
                drainSlice();
            }
            assertEquals(1, modernAccess.loadCalls.get(), "modern bridge did not start the fake load");
            assertTrue(modernAccess.loadMainFlags.stream().allMatch(Boolean::booleanValue));
        }

        private void drainCurrent() {
            for (int slice = 0; slice < 40; slice++) {
                drainSlice();
                if (!scheduler.hasDueTasks()) return;
            }
            throw new AssertionError("current-slice work did not quiesce");
        }

        private void drainSlice() {
            scheduler.runMainTasks();
            runAsyncWorker(scheduler, "lifecycle-fixture-async");
            scheduler.runMainTasks();
        }

        private void assertReloadRejected(String phase) {
            PluginSettings settings = lifecycle.settings();
            EvosApiClient api = lifecycle.api();
            Object scheduler = lifecycle.scheduler();
            Object runner = lifecycle.runner();
            Object poller = lifecycle.poller();
            Object links = lifecycle.links();
            int apiCount = apis.size();
            int reloads = settingsReloads.get();

            assertFalse(lifecycle.reload(), "reload accepted while " + phase + " was active");
            assertSame(settings, lifecycle.settings(), phase + " changed settings");
            assertSame(api, lifecycle.api(), phase + " changed the API");
            assertSame(scheduler, lifecycle.scheduler(), phase + " changed scheduler");
            assertSame(runner, lifecycle.runner(), phase + " changed runner");
            assertSame(poller, lifecycle.poller(), phase + " changed poller");
            assertSame(links, lifecycle.links(), phase + " changed links");
            assertEquals(apiCount, apis.size(), phase + " constructed an API");
            assertEquals(reloads, settingsReloads.get(), phase + " reloaded settings");
            assertTrue(apis.stream().noneMatch(ControllableApi::isClosed),
                    phase + " closed an API generation");
        }

        /** Reflective access to the existing Task 6 bridge boundary; no production edit. */
        private final class ModernAccess {
            private final CompletableFuture<Object> load = new CompletableFuture<>();
            private final AtomicInteger loadCalls = new AtomicInteger();
            private final AtomicInteger stopCount = new AtomicInteger();
            private final List<Boolean> loadMainFlags = new CopyOnWriteArrayList<>();
            private final List<Boolean> getLogMainFlags = new CopyOnWriteArrayList<>();
            private final List<Boolean> stopMainFlags = new CopyOnWriteArrayList<>();
            private final List<Boolean> logAllMainFlags = new CopyOnWriteArrayList<>();
            private final List<String> offMainCalls = new CopyOnWriteArrayList<>();
            private volatile boolean retentionStopped;
            private Object captureProxy;

            private SkriptBridge createBridge() {
                try {
                    Class<?> bridgeType = Class.forName("com.evoslabs.plugin.skript.ModernSkriptBridge");
                    Class<?> accessType = Class.forName(
                            "com.evoslabs.plugin.skript.ModernSkriptBridge$SkriptAccess");
                    Class<?> captureType = Class.forName(
                            "com.evoslabs.plugin.skript.ModernSkriptBridge$LogCapture");
                    ClassLoader loader = bridgeType.getClassLoader();
                    captureProxy = Proxy.newProxyInstance(loader, new Class<?>[]{captureType},
                            this::invokeCapture);
                    Object accessProxy = Proxy.newProxyInstance(loader, new Class<?>[]{accessType},
                            this::invokeAccess);
                    Constructor<com.evoslabs.plugin.skript.SkriptContext> contextConstructor =
                            com.evoslabs.plugin.skript.SkriptContext.class.getDeclaredConstructor(
                                    org.bukkit.plugin.Plugin.class);
                    contextConstructor.setAccessible(true);
                    com.evoslabs.plugin.skript.SkriptContext context =
                            contextConstructor.newInstance(new Object[]{null});
                    Constructor<?> bridgeConstructor = bridgeType.getDeclaredConstructor(
                            com.evoslabs.plugin.skript.SkriptContext.class,
                            Path.class,
                            com.evoslabs.plugin.util.PluginScheduler.class,
                            accessType);
                    bridgeConstructor.setAccessible(true);
                    return (SkriptBridge) bridgeConstructor.newInstance(
                            context, temp, scheduler, accessProxy);
                } catch (ReflectiveOperationException exception) {
                    throw new AssertionError("could not open the existing modern bridge test boundary", exception);
                }
            }

            private Object invokeAccess(Object proxy, Method method, Object[] args) {
                if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method, args);
                recordOffMain(method.getName());
                return switch (method.getName()) {
                    case "loadedScripts" -> Set.of();
                    case "unloadScripts" -> null;
                    case "loadScripts" -> {
                        loadCalls.incrementAndGet();
                        loadMainFlags.add(scheduler.isMainThread());
                        yield load;
                    }
                    case "isAsync" -> true;
                    case "startRetainingLog" -> captureProxy;
                    case "logAll" -> {
                        logAllMainFlags.add(scheduler.isMainThread());
                        yield null;
                    }
                    default -> throw new AssertionError("unexpected SkriptAccess call: " + method);
                };
            }

            private Object invokeCapture(Object proxy, Method method, Object[] args) {
                if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method, args);
                recordOffMain(method.getName());
                return switch (method.getName()) {
                    case "getLog" -> {
                        getLogMainFlags.add(scheduler.isMainThread());
                        yield List.of();
                    }
                    case "stop" -> {
                        stopMainFlags.add(scheduler.isMainThread());
                        stopCount.incrementAndGet();
                        retentionStopped = true;
                        yield null;
                    }
                    default -> throw new AssertionError("unexpected LogCapture call: " + method);
                };
            }

            private Object objectMethod(Object proxy, Method method, Object[] args) {
                return switch (method.getName()) {
                    case "toString" -> "ModernAccessProxy";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new AssertionError("unexpected Object call: " + method);
                };
            }

            private void recordOffMain(String call) {
                if (!scheduler.isMainThread()) offMainCalls.add(call);
            }
        }

        private void assertNoTaskFailures() {
            if (!scheduler.taskFailures().isEmpty()) {
                throw new AssertionError("scheduler task failures: " + scheduler.taskFailures());
            }
        }
    }
}
