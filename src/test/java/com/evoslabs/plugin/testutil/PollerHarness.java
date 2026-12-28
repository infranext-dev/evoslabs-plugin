package com.evoslabs.plugin.testutil;

import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.sync.JobRunner;
import com.evoslabs.plugin.sync.SyncPoller;
import com.evoslabs.plugin.util.PluginScheduler;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Deterministic poller/link fixture with explicit scheduler slices and real-thread controls.
 *
 * <p>None of the drain helpers advances time implicitly. In particular,
 * {@link #runAllTasks()} is only a current-slice alias, just like
 * {@link FakeScheduler#runAllTasks()}; delayed work requires {@link #advanceTime(long)}.
 * The scheduler does not hold its queue monitor while executing user code, so tests can
 * use two real threads and latches without a false deadlock.</p>
 */
public final class PollerHarness {
    private final Path temp;
    private final ManualScheduler scheduler;
    private final ControllableApi api;
    private final ServerTokenStore tokenStore;
    private final FakeRunner runner;
    private final SyncPoller poller;
    private final Logger logger;
    private final List<String> logMessages = new CopyOnWriteArrayList<>();
    private final AtomicInteger fingerprintCalls = new AtomicInteger();
    private final List<Boolean> fingerprintMainFlags = new CopyOnWriteArrayList<>();
    private final Object claimLock = new Object();
    private volatile PluginSettings settings;
    private volatile List<String> installedPlugins;
    private volatile Boolean permissionPluginPresent;
    private final AtomicReference<LatchControl> fingerprintBlock = new AtomicReference<>();

    /** Creates and starts a poller, matching the concise Task 8 brief example. */
    public PollerHarness() {
        this(true);
    }

    public PollerHarness(boolean autoStart) {
        try {
            temp = Files.createTempDirectory("evoslabs-poller-test");
            tokenStore = new ServerTokenStore(temp);
            tokenStore.write("token");
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        scheduler = new ManualScheduler();
        api = new ControllableApi(scheduler);
        runner = new FakeRunner(scheduler);
        settings = new PluginSettings(
                "https://api.example.test", "evoslabs", 5, 0L, 60_000L, true, "test-server");
        logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                logMessages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        poller = new SyncPoller(
                scheduler,
                () -> settings,
                tokenStore,
                () -> api,
                runner,
                this::captureFingerprint,
                logger,
                claimLock,
                scheduler.clock()::millis
        );
        if (autoStart) poller.start();
    }

    private ApiTypes.ServerInfo captureFingerprint() {
        fingerprintCalls.incrementAndGet();
        fingerprintMainFlags.add(scheduler.isMainThread());
        LatchControl control = fingerprintBlock.getAndSet(null);
        if (control != null) {
            control.entered.countDown();
            await(control.release);
        }
        ApiTypes.ServerInfo info = new ApiTypes.ServerInfo();
        info.name = settings.serverName();
        info.fork = "test";
        info.mcVersion = "1.21";
        info.skriptVersion = "fake";
        info.pluginVersion = "test";
        info.addons = List.of();
        info.installedPlugins = installedPlugins;
        info.permissionPluginPresent = permissionPluginPresent;
        return info;
    }

    public void serverState(List<String> plugins, Boolean permissionPluginPresent) {
        this.installedPlugins = plugins == null ? null : List.copyOf(plugins);
        this.permissionPluginPresent = permissionPluginPresent;
    }

    public SyncPoller poller() {
        return poller;
    }

    public ControllableApi api() {
        return api;
    }

    public FakeRunner runner() {
        return runner;
    }

    public ManualScheduler scheduler() {
        return scheduler;
    }

    public ServerTokenStore tokenStore() {
        return tokenStore;
    }

    public Path temp() {
        return temp;
    }

    public Logger logger() {
        return logger;
    }

    public List<String> logMessages() {
        return List.copyOf(logMessages);
    }

    public Object claimLock() {
        return claimLock;
    }

    public int fingerprintCalls() {
        return fingerprintCalls.get();
    }

    public List<Boolean> fingerprintMainFlags() {
        return List.copyOf(fingerprintMainFlags);
    }

    public void blockNextFingerprint(CountDownLatch entered, CountDownLatch release) {
        fingerprintBlock.set(new LatchControl(entered, release));
    }

    public void settings(PluginSettings settings) {
        this.settings = settings;
    }

    public PluginSettings settings() {
        return settings;
    }

    /** Advance to a timer slice, then drive capture, HTTP, and response explicitly. */
    public void tick() {
        scheduler.advanceTime(5_000L);
        scheduler.runAsyncTasks();
        scheduler.runMainTasks();
        scheduler.runAsyncTasks();
        scheduler.runMainTasks();
    }

    /** Drive only through main capture; the accepted async HTTP stage remains queued. */
    public void tickThroughCapture() {
        scheduler.advanceTime(5_000L);
        scheduler.runAsyncTasks();
        scheduler.runMainTasks();
    }

    public void runMainTasks() {
        scheduler.runMainTasks();
    }

    public void runAsyncTasks() {
        scheduler.runAsyncTasks();
    }

    public void runDueTasks() {
        scheduler.runDueTasks();
    }

    /** Current-slice alias only; never advances time or drains future delayed work. */
    public void runAllTasks() {
        runDueTasks();
    }

    public void advanceTime(long millis) {
        scheduler.advanceTime(millis);
    }

    /** Runs current async work on a real worker while this thread drains main work. */
    public void runAsyncWorkerWithMainDrain() {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                scheduler.runAsyncTasks();
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        }, "poller-harness-async");
        worker.start();
        join(worker);
        runMainTasks();
        if (failure.get() != null) throw new AssertionError("async worker failed", failure.get());
        assertNoTaskFailures();
    }

    public void assertNoTaskFailures() {
        if (!scheduler.taskFailures().isEmpty()) {
            throw new AssertionError("scheduler task failures: " + scheduler.taskFailures());
        }
    }

    public static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for test latch");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    public static void join(Thread thread) {
        try {
            thread.join(5_000L);
            if (thread.isAlive()) throw new AssertionError("worker did not terminate: " + thread.getName());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private record LatchControl(CountDownLatch entered, CountDownLatch release) {
    }

    /** A controllable JobRunner boundary; production handoff remains in SyncJobRunner. */
    public static final class FakeRunner implements JobRunner {
        private final ManualScheduler scheduler;
        private final List<RunCall> calls = new CopyOnWriteArrayList<>();
        private final AtomicInteger activeCalls = new AtomicInteger();
        private final AtomicInteger maxActiveCalls = new AtomicInteger();
        private final CompletableFuture<Void> closeFuture = new CompletableFuture<>();
        private final AtomicReference<LatchControl> runBlock = new AtomicReference<>();
        private volatile boolean running;
        private volatile boolean closed;
        private volatile boolean autoCompleteClose = true;
        private volatile RunResult result = RunResult.ACCEPTED;

        public FakeRunner(ManualScheduler scheduler) {
            this.scheduler = scheduler;
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        public void setRunning(boolean running) {
            this.running = running;
        }

        public void setRunResult(RunResult result) {
            this.result = result;
        }

        @Override
        public RunResult run(String projectId, ApiTypes.JobRef job, String token) {
            int active = activeCalls.incrementAndGet();
            maxActiveCalls.accumulateAndGet(active, Math::max);
            calls.add(new RunCall(projectId, job.id, token, scheduler.isMainThread(),
                    Thread.currentThread().getName()));
            try {
                LatchControl control = runBlock.getAndSet(null);
                if (control != null) {
                    control.entered.countDown();
                    await(control.release);
                }
                if (closed) return RunResult.CLOSED;
                return result;
            } finally {
                activeCalls.decrementAndGet();
            }
        }

        @Override
        public CompletableFuture<Void> close() {
            closed = true;
            if (autoCompleteClose) closeFuture.complete(null);
            return closeFuture;
        }

        public void autoCompleteClose(boolean value) {
            autoCompleteClose = value;
        }

        public void completeClose() {
            closeFuture.complete(null);
        }

        public void blockNextRun(CountDownLatch entered, CountDownLatch release) {
            runBlock.set(new LatchControl(entered, release));
        }

        public List<RunCall> calls() {
            return List.copyOf(calls);
        }

        public int maxActiveCalls() {
            return maxActiveCalls.get();
        }

        public record RunCall(String projectId, String jobId, String token,
                              boolean main, String threadName) {
        }
    }

    /** No-network API with one-shot latches before each delegate call. */
    public static class ControllableApi extends FakeEvosApi {
        private final ManualScheduler scheduler;
        private final AtomicReference<LatchControl> pollBlock = new AtomicReference<>();
        private final AtomicReference<LatchControl> snapshotBlock = new AtomicReference<>();
        private final AtomicReference<LatchControl> filesBlock = new AtomicReference<>();
        private final AtomicReference<LatchControl> postResultBlock = new AtomicReference<>();
        private final AtomicReference<LatchControl> requestSyncBlock = new AtomicReference<>();
        private final AtomicReference<LatchControl> linkBlock = new AtomicReference<>();
        private final AtomicReference<LatchControl> unlinkBlock = new AtomicReference<>();
        private final AtomicReference<LatchControl> closeBlock = new AtomicReference<>();
        private final List<Boolean> pollMainFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> requestSyncMainFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> linkMainFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> unlinkMainFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> closeMainFlags = new CopyOnWriteArrayList<>();
        private final List<String> pollThreadNames = new CopyOnWriteArrayList<>();
        private final List<String> requestSyncThreadNames = new CopyOnWriteArrayList<>();
        private final List<String> linkThreadNames = new CopyOnWriteArrayList<>();
        private final List<String> unlinkThreadNames = new CopyOnWriteArrayList<>();
        private final List<String> closeThreadNames = new CopyOnWriteArrayList<>();
        private final List<Boolean> pollDaemonFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> requestSyncDaemonFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> linkDaemonFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> unlinkDaemonFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> closeDaemonFlags = new CopyOnWriteArrayList<>();
        private final AtomicInteger closeCount = new AtomicInteger();
        private final AtomicInteger pollAttempts = new AtomicInteger();
        private final AtomicInteger linkAttempts = new AtomicInteger();
        private volatile ApiException pollFailure;
        private volatile ApiException linkFailure;

        public ControllableApi(ManualScheduler scheduler) {
            this.scheduler = scheduler;
        }

        @Override
        public ApiTypes.PollResponse poll(String token, ApiTypes.ServerInfo info)
                throws ApiException, IOException, InterruptedException {
            pollAttempts.incrementAndGet();
            pollMainFlags.add(scheduler.isMainThread());
            recordThread(pollThreadNames, pollDaemonFlags);
            awaitBlock(pollBlock);
            if (pollFailure != null) throw pollFailure;
            return super.poll(token, info);
        }

        @Override
        public ApiTypes.Snapshot snapshot(String token) throws ApiException, IOException, InterruptedException {
            awaitBlock(snapshotBlock);
            return super.snapshot(token);
        }

        @Override
        public List<ApiTypes.FileContent> files(
                String token, String snapshotId, List<String> paths)
                throws ApiException, IOException, InterruptedException {
            awaitBlock(filesBlock);
            return super.files(token, snapshotId, paths);
        }

        @Override
        public void postResult(String token, String jobId, ApiTypes.SyncResult result)
                throws ApiException, IOException, InterruptedException {
            awaitBlock(postResultBlock);
            super.postResult(token, jobId, result);
        }

        @Override
        public void requestSync(String token) throws ApiException, IOException, InterruptedException {
            requestSyncMainFlags.add(scheduler.isMainThread());
            recordThread(requestSyncThreadNames, requestSyncDaemonFlags);
            awaitBlock(requestSyncBlock);
            super.requestSync(token);
        }

        @Override
        public ApiTypes.LinkResponse link(String code, String previousToken, ApiTypes.ServerInfo info)
                throws ApiException, IOException, InterruptedException {
            linkAttempts.incrementAndGet();
            linkMainFlags.add(scheduler.isMainThread());
            recordThread(linkThreadNames, linkDaemonFlags);
            awaitBlock(linkBlock);
            if (linkFailure != null) throw linkFailure;
            return super.link(code, previousToken, info);
        }

        @Override
        public void unlink(String token) throws ApiException, IOException, InterruptedException {
            unlinkMainFlags.add(scheduler.isMainThread());
            recordThread(unlinkThreadNames, unlinkDaemonFlags);
            awaitBlock(unlinkBlock);
            super.unlink(token);
        }

        @Override
        public void close() {
            closeCount.incrementAndGet();
            closeMainFlags.add(scheduler.isMainThread());
            recordThread(closeThreadNames, closeDaemonFlags);
            awaitBlock(closeBlock);
            super.close();
        }

        private static void recordThread(List<String> names, List<Boolean> daemonFlags) {
            Thread thread = Thread.currentThread();
            names.add(thread.getName());
            daemonFlags.add(thread.isDaemon());
        }

        private static void awaitBlock(AtomicReference<LatchControl> reference) {
            LatchControl control = reference.getAndSet(null);
            if (control != null) {
                control.entered.countDown();
                await(control.release);
            }
        }

        public int pollAttempts() {
            return pollAttempts.get();
        }

        public void blockPoll(CountDownLatch entered, CountDownLatch release) {
            pollBlock.set(new LatchControl(entered, release));
        }

        public void blockSnapshot(CountDownLatch entered, CountDownLatch release) {
            snapshotBlock.set(new LatchControl(entered, release));
        }

        public void blockFiles(CountDownLatch entered, CountDownLatch release) {
            filesBlock.set(new LatchControl(entered, release));
        }

        public void blockPostResult(CountDownLatch entered, CountDownLatch release) {
            postResultBlock.set(new LatchControl(entered, release));
        }

        public void blockRequestSync(CountDownLatch entered, CountDownLatch release) {
            requestSyncBlock.set(new LatchControl(entered, release));
        }

        public int linkAttempts() {
            return linkAttempts.get();
        }

        public void blockLink(CountDownLatch entered, CountDownLatch release) {
            linkBlock.set(new LatchControl(entered, release));
        }

        public void blockUnlink(CountDownLatch entered, CountDownLatch release) {
            unlinkBlock.set(new LatchControl(entered, release));
        }

        public void blockClose(CountDownLatch entered, CountDownLatch release) {
            closeBlock.set(new LatchControl(entered, release));
        }

        public void failPoll(ApiException failure) {
            pollFailure = failure;
        }

        public void failLink(ApiException failure) {
            linkFailure = failure;
        }

        public List<Boolean> pollMainFlags() {
            return List.copyOf(pollMainFlags);
        }

        public List<Boolean> requestSyncMainFlags() {
            return List.copyOf(requestSyncMainFlags);
        }

        public List<Boolean> linkMainFlags() {
            return List.copyOf(linkMainFlags);
        }

        public List<Boolean> unlinkMainFlags() {
            return List.copyOf(unlinkMainFlags);
        }

        public int closeCount() {
            return closeCount.get();
        }

        public List<Boolean> closeMainFlags() {
            return List.copyOf(closeMainFlags);
        }

        public List<String> pollThreadNames() {
            return List.copyOf(pollThreadNames);
        }

        public List<String> requestSyncThreadNames() {
            return List.copyOf(requestSyncThreadNames);
        }

        public List<String> linkThreadNames() {
            return List.copyOf(linkThreadNames);
        }

        public List<String> unlinkThreadNames() {
            return List.copyOf(unlinkThreadNames);
        }

        public List<String> closeThreadNames() {
            return List.copyOf(closeThreadNames);
        }

        public List<Boolean> pollDaemonFlags() {
            return List.copyOf(pollDaemonFlags);
        }

        public List<Boolean> requestSyncDaemonFlags() {
            return List.copyOf(requestSyncDaemonFlags);
        }

        public List<Boolean> linkDaemonFlags() {
            return List.copyOf(linkDaemonFlags);
        }

        public List<Boolean> unlinkDaemonFlags() {
            return List.copyOf(unlinkDaemonFlags);
        }

        public List<Boolean> closeDaemonFlags() {
            return List.copyOf(closeDaemonFlags);
        }
    }

    /** Manual scheduler with thread-local main identity and no monitor held across callbacks. */
    public static final class ManualScheduler implements PluginScheduler {
        private final MutableClock clock = new MutableClock();
        private final Thread mainThread = Thread.currentThread();
        private final ThreadLocal<Boolean> mainIdentity =
                ThreadLocal.withInitial(() -> Thread.currentThread() == mainThread);
        private final List<ScheduledTask> tasks = new ArrayList<>();
        private final List<Throwable> failures = new CopyOnWriteArrayList<>();
        private long nextId;
        private volatile boolean rejectMain;
        private volatile boolean rejectMainLater;
        private volatile boolean rejectAsync;
        private volatile boolean rejectAsyncLater;
        private volatile boolean rejectTimer;
        private volatile boolean submitThenThrowMain;
        private volatile boolean submitThenThrowAsync;
        private volatile boolean lastRejectionWasSubmitted;
        private final AtomicBoolean failNextTimerCancel = new AtomicBoolean();
        private final AtomicInteger rejections = new AtomicInteger();
        private final AtomicInteger timerCancelAttempts = new AtomicInteger();

        @Override
        public boolean isMainThread() {
            return mainIdentity.get();
        }

        @Override
        public Handle runOnMain(Runnable task) {
            if (rejectMain) throw rejection(false);
            Handle handle = schedule(task, 0L, 0L, true);
            if (submitThenThrowMain) throw rejection(true);
            return handle;
        }

        @Override
        public Handle runAsync(Runnable task) {
            if (rejectAsync) throw rejection(false);
            Handle handle = schedule(task, 0L, 0L, false);
            if (submitThenThrowAsync) throw rejection(true);
            return handle;
        }

        @Override
        public Handle runOnMainLater(Runnable task, long delayMs) {
            if (rejectMainLater) throw rejection(false);
            return schedule(task, delayMs, 0L, true);
        }

        @Override
        public Handle runAsyncLater(Runnable task, long delayMs) {
            if (rejectAsyncLater) throw rejection(false);
            return schedule(task, delayMs, 0L, false);
        }

        @Override
        public Handle runAsyncTimer(Runnable task, long initialDelayMs, long periodMs) {
            if (periodMs <= 0L) throw new IllegalArgumentException("periodMs must be positive");
            if (rejectTimer || rejectAsyncLater) throw rejection(false);
            return schedule(task, initialDelayMs, periodMs, false);
        }

        @Override
        public boolean wasSubmitted(RuntimeException rejection) {
            return rejection instanceof SchedulerRejection scheduled && scheduled.submitted;
        }

        private synchronized Handle schedule(Runnable task, long delayMs, long periodMs, boolean main) {
            ScheduledTask scheduled = new ScheduledTask(
                    nextId++, task, clock.millis() + Math.max(0L, delayMs), periodMs, main);
            tasks.add(scheduled);
            return scheduled;
        }

        private IllegalStateException rejection(boolean submitted) {
            rejections.incrementAndGet();
            lastRejectionWasSubmitted = submitted;
            return new SchedulerRejection(submitted);
        }

        private static final class SchedulerRejection extends IllegalStateException {
            private final boolean submitted;

            private SchedulerRejection(boolean submitted) {
                super(submitted ? "scheduler enqueued task before rejection" : "scheduler rejected task");
                this.submitted = submitted;
            }
        }

        public MutableClock clock() {
            return clock;
        }

        public void advanceTime(long millis) {
            clock.advance(millis);
        }

        public void runMainTasks() {
            runDue(true);
        }

        public void runAsyncTasks() {
            runDue(false);
        }

        public void runDueTasks() {
            runDue(null);
        }

        /** Current-slice alias only; no time advance and no future-work drain. */
        public void runAllTasks() {
            runDueTasks();
        }

        private void runDue(Boolean mainFilter) {
            while (true) {
                ScheduledTask next;
                synchronized (this) {
                    next = null;
                    long now = clock.millis();
                    for (ScheduledTask candidate : tasks) {
                        if (candidate.cancelled || candidate.done || candidate.dueMs > now) continue;
                        if (mainFilter != null && candidate.main != mainFilter) continue;
                        if (next == null || candidate.dueMs < next.dueMs
                                || (candidate.dueMs == next.dueMs && candidate.id < next.id)) {
                            next = candidate;
                        }
                    }
                    if (next == null) return;
                    if (next.periodMs > 0L) next.dueMs = now + next.periodMs;
                    else next.done = true;
                }
                boolean previous = mainIdentity.get();
                mainIdentity.set(next.main);
                try {
                    next.task.run();
                } catch (Throwable throwable) {
                    failures.add(throwable);
                } finally {
                    mainIdentity.set(previous);
                }
            }
        }

        public synchronized boolean hasDueTasks() {
            long now = clock.millis();
            for (ScheduledTask task : tasks) {
                if (!task.cancelled && !task.done && task.dueMs <= now) return true;
            }
            return false;
        }

        public synchronized int pendingTaskCount() {
            int count = 0;
            for (ScheduledTask task : tasks) if (!task.cancelled && !task.done) count++;
            return count;
        }

        public synchronized void cancelAll() {
            for (ScheduledTask task : tasks) task.cancel();
        }

        public List<Throwable> taskFailures() {
            return List.copyOf(failures);
        }

        public void rejectMain(boolean value) {
            rejectMain = value;
        }

        public void rejectMainLater(boolean value) {
            rejectMainLater = value;
        }

        public void rejectAsync(boolean value) {
            rejectAsync = value;
        }

        public void rejectAsyncLater(boolean value) {
            rejectAsyncLater = value;
        }

        public void rejectTimer(boolean value) {
            rejectTimer = value;
        }

        public void submitThenThrowMain(boolean value) {
            submitThenThrowMain = value;
        }

        public void submitThenThrowAsync(boolean value) {
            submitThenThrowAsync = value;
        }

        public void failNextTimerCancel() {
            failNextTimerCancel.set(true);
        }

        public int rejections() {
            return rejections.get();
        }

        public boolean lastRejectionWasSubmitted() {
            return lastRejectionWasSubmitted;
        }

        public int timerCancelAttempts() {
            return timerCancelAttempts.get();
        }

        public synchronized int activeTimerCount() {
            return activeTimerHandles().size();
        }

        public synchronized List<PluginScheduler.Handle> activeTimerHandles() {
            List<PluginScheduler.Handle> handles = new ArrayList<>();
            for (ScheduledTask task : tasks) {
                if (task.periodMs > 0L && !task.cancelled && !task.done) handles.add(task);
            }
            return List.copyOf(handles);
        }

        private final class ScheduledTask implements Handle {
            private final long id;
            private final Runnable task;
            private final long periodMs;
            private final boolean main;
            private long dueMs;
            private volatile boolean cancelled;
            private boolean done;

            private ScheduledTask(long id, Runnable task, long dueMs, long periodMs, boolean main) {
                this.id = id;
                this.task = task;
                this.dueMs = dueMs;
                this.periodMs = periodMs;
                this.main = main;
            }

            @Override
            public void cancel() {
                if (periodMs > 0L) {
                    timerCancelAttempts.incrementAndGet();
                    if (failNextTimerCancel.compareAndSet(true, false)) {
                        throw new IllegalStateException("timer cancellation rejected");
                    }
                }
                cancelled = true;
            }

            @Override
            public boolean isCancelled() {
                return cancelled;
            }
        }
    }
}
