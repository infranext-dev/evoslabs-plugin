package com.evoslabs.plugin.testutil;

import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.log.ConsoleCapture;
import com.evoslabs.plugin.skript.SkriptBridge;
import com.evoslabs.plugin.sync.JobRunner;
import com.evoslabs.plugin.sync.SyncJobRunner;
import com.evoslabs.plugin.sync.SyncStateStore;
import com.evoslabs.plugin.util.PluginScheduler;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.WatchEvent;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.logging.Logger;

/**
 * Deterministic runner fixture with real files and explicit scheduler slices.
 *
 * <p>The small scheduler below deliberately does not hold its queue monitor
 * while running a task. That lets a real worker execute the old runner's
 * blocking main-thread wait while the test thread drains main work. It also
 * makes the real-two-thread rejection/timeout tests possible. As with
 * {@link FakeScheduler}, {@code runAllTasks()} is only a current-slice alias;
 * callers must advance time and select main/async/due drains explicitly.</p>
 */
public final class JobRunnerHarness {
    public static final String SCRIPT = "scripts/hello.sk";
    public static final String CLAIMED_TOKEN = "claimed-token";

    private final Path temp;
    private final HarnessClock clock;
    private final HarnessScheduler scheduler;
    private final ControllableApi api;
    private final TrackingSkriptBridge bridge;
    private final ServerTokenStore tokenStore;
    private final SyncStateStore stateStore;
    private volatile PluginSettings settings;
    private final Logger logger;
    private final List<ConsoleCapture> captures = new CopyOnWriteArrayList<>();
    private final SyncJobRunner runner;
    private final ApiTypes.ServerInfo info;
    private final AtomicInteger fingerprintCalls = new AtomicInteger();
    private final Map<Integer, FingerprintControl> fingerprintControls = new ConcurrentHashMap<>();
    private final List<Boolean> registeredCommandMainFlags = new CopyOnWriteArrayList<>();
    private volatile List<String> registeredCommands;
    private volatile Path managedRoot;

    public JobRunnerHarness() {
        this(createTempDirectory());
    }

    public JobRunnerHarness(Path temp) {
        this(temp, 60_000L, 0L, true);
    }

    public JobRunnerHarness(Path temp, long reloadTimeoutMs, long verifyWindowMs, boolean modern) {
        this.temp = temp;
        this.managedRoot = temp;
        try {
            Files.createDirectories(temp);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        this.clock = new HarnessClock();
        this.scheduler = new HarnessScheduler(clock);
        this.api = new ControllableApi();
        this.bridge = new TrackingSkriptBridge(temp, modern, scheduler);
        this.tokenStore = new ServerTokenStore(temp);
        this.stateStore = new SyncStateStore(temp);
        this.settings = new PluginSettings(
                "https://api.example.test",
                "evoslabs",
                5,
                verifyWindowMs,
                reloadTimeoutMs,
                true,
                "test-server"
        );
        this.logger = Logger.getAnonymousLogger();
        this.logger.setUseParentHandlers(false);
        this.info = new ApiTypes.ServerInfo();
        this.info.name = "test-server";
        this.info.fork = "test";
        this.info.mcVersion = "1.21";
        this.info.skriptVersion = "fake";
        this.info.pluginVersion = "test";
        this.info.addons = List.of();

        try {
            tokenStore.write("local-file-token");
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        api.setSnapshot(snapshot());
        api.setFiles(List.of(fileContent()));

        this.runner = new SyncJobRunner(
                null,
                scheduler,
                () -> settings,
                tokenStore,
                stateStore,
                () -> api,
                temp.resolve("backups"),
                clock,
                current -> new SyncJobRunner.BridgeSession(bridge, managedRoot),
                this::captureFingerprint,
                () -> {
                    ConsoleCapture capture = new ConsoleCapture(logger);
                    captures.add(capture);
                    return capture;
                },
                logger,
                this::captureRegisteredCommands
        );
    }

    public SyncJobRunner runner() {
        return runner;
    }

    public HarnessScheduler scheduler() {
        return scheduler;
    }

    public ControllableApi api() {
        return api;
    }

    public TrackingSkriptBridge bridge() {
        return bridge;
    }

    public ServerTokenStore tokenStore() {
        return tokenStore;
    }

    public SyncStateStore stateStore() {
        return stateStore;
    }

    public Path temp() {
        return temp;
    }

    public void useManagedRoot(Path path) {
        managedRoot = path;
    }

    public void autoReload(boolean value) {
        PluginSettings current = settings;
        settings = new PluginSettings(
                current.apiUrl(),
                current.scriptsFolder(),
                current.pollIntervalSeconds(),
                current.verifyWindowMs(),
                current.reloadTimeoutMs(),
                value,
                current.serverName()
        );
    }

    /** Block the clock read in buildResult without holding the clock monitor. */
    public void blockBuildResultClock(CountDownLatch entered, CountDownLatch release) {
        clock.blockBuildResult(entered, release);
    }

    public void controlFingerprint(
            int call,
            CountDownLatch entered,
            CountDownLatch release,
            RuntimeException failure
    ) {
        fingerprintControls.put(call, new FingerprintControl(entered, release, failure));
    }

    public void registeredCommands(List<String> commands) {
        this.registeredCommands = commands == null ? null : List.copyOf(commands);
    }

    public List<Boolean> registeredCommandMainFlags() {
        return List.copyOf(registeredCommandMainFlags);
    }

    private List<String> captureRegisteredCommands() {
        registeredCommandMainFlags.add(scheduler.isMainThread());
        return registeredCommands;
    }

    private ApiTypes.ServerInfo captureFingerprint() {
        int call = fingerprintCalls.incrementAndGet();
        FingerprintControl control = fingerprintControls.get(call);
        if (control != null) {
            control.entered().countDown();
            awaitLatch(control.release());
            if (control.failure() != null) throw control.failure();
        }
        return info;
    }

    public int fingerprintCalls() {
        return fingerprintCalls.get();
    }

    public List<ConsoleCapture> captures() {
        return List.copyOf(captures);
    }

    public JobRunner.RunResult claimJob(String id) {
        ApiTypes.JobRef job = new ApiTypes.JobRef();
        job.id = id;
        job.requestedAt = clock.millis();
        return runner.run("project", job, CLAIMED_TOKEN);
    }

    /** Claim the default job and drain only until its reload handle exists. */
    public void startJob() {
        assertEqualsRunResult(JobRunner.RunResult.ACCEPTED, claimJob("job-1"));
        drainUntilReload();
    }

    public void startJob(String id) {
        assertEqualsRunResult(JobRunner.RunResult.ACCEPTED, claimJob(id));
        drainUntilReload();
    }

    private static void assertEqualsRunResult(JobRunner.RunResult expected, JobRunner.RunResult actual) {
        if (expected != actual) {
            throw new AssertionError("expected run result " + expected + " but got " + actual);
        }
    }

    /**
     * Drain current work until reload starts. Async work runs on a real worker
     * while this thread drains main work, so the baseline's future.get(15s)
     * cannot deadlock the fixture. No delayed task is run implicitly.
     */
    private void drainUntilReload() {
        for (int slice = 0; slice < 40; slice++) {
            runMainTasks();
            if (reloadStartedOrFinished()) return;
            runAsyncWorkerWithMainDrain();
            runMainTasks();
            if (reloadStartedOrFinished()) return;
            if (!scheduler.hasDueTasks()) return;
        }
        throw new AssertionError("reload did not start within the deterministic preparation slices");
    }

    private boolean reloadStartedOrFinished() {
        return !bridge.requests().isEmpty() || !runner.isRunning() || !postedResults().isEmpty();
    }

    /** Run currently due async work on a worker while draining main on this thread. */
    public void runAsyncWorkerWithMainDrain() {
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                scheduler.runAsyncTasks();
            } catch (Throwable throwable) {
                workerFailure.set(throwable);
            }
        }, "job-runner-harness-async");
        worker.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        try {
            while (worker.isAlive()) {
                runMainTasks();
                worker.join(10L);
                if (System.nanoTime() > deadline) {
                    scheduler.cancelAll();
                    throw new AssertionError("async worker did not finish; main drain may be stranded");
                }
            }
            worker.join(1_000L);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
        runMainTasks();
        if (workerFailure.get() != null) {
            throw new AssertionError("async worker failed", workerFailure.get());
        }
    }

    /** Explicit current-slice main drain; no clock advancement. */
    public void runMainTasks() {
        scheduler.runMainTasks();
    }

    /** Explicit current-slice async drain; no clock advancement. */
    public void runAsyncTasks() {
        scheduler.runAsyncTasks();
    }

    /** Explicit current-slice due drain; no clock advancement. */
    public void runDueTasks() {
        scheduler.runDueTasks();
    }

    /** Current-slice alias only; it never advances time or drains future work. */
    public void runAllTasks() {
        runDueTasks();
    }

    /**
     * Drain both due types with async work on a worker and main work here.
     * This is a harness helper, not FakeScheduler.runAllTasks(): time is never
     * advanced and future delayed work remains pending.
     */
    public void runDueTasksConcurrently() {
        for (int slice = 0; slice < 40; slice++) {
            runMainTasks();
            runAsyncWorkerWithMainDrain();
            runMainTasks();
            if (!scheduler.hasDueTasks()) return;
        }
        throw new AssertionError("due work did not quiesce");
    }

    public void advanceTime(long millis) {
        scheduler.advanceTime(millis);
    }

    public long clockMillis() {
        return clock.millis();
    }

    public void completeReloadSuccessfully() {
        bridge.completeReloadSuccessfully();
    }

    public void completeReload(SkriptBridge.ReloadReport report) {
        bridge.completeReload(report);
    }

    public void failReload(Throwable throwable) {
        bridge.failReload(throwable);
    }

    public List<ApiTypes.SyncResult> postedResults() {
        return api.postedResults();
    }

    /** Test-only bound for a real fallback worker; production never waits. */
    public void awaitPostCount(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (postedResults().size() < expected && System.nanoTime() < deadline) {
            Thread.sleep(5L);
        }
        if (postedResults().size() != expected) {
            throw new AssertionError("expected " + expected + " posts but got " + postedResults().size());
        }
    }

    public List<FakeEvosApi.PostedResult> postedCalls() {
        return api.postResultCalls();
    }

    public int pendingTaskCount() {
        return scheduler.pendingTaskCount();
    }

    public List<Throwable> taskFailures() {
        return scheduler.taskFailures();
    }

    public void assertNoTaskFailures() {
        if (!taskFailures().isEmpty()) {
            throw new AssertionError("scheduler task failures: " + taskFailures());
        }
    }

    /** Test-only bound for the finalizer's post-HTTP finally transition. */
    public void awaitNotRunning() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (runner.isRunning() && System.nanoTime() < deadline) {
            Thread.sleep(5L);
        }
        if (runner.isRunning()) throw new AssertionError("runner did not finish its terminal finalizer");
    }

    public void deleteTokenFile() throws IOException {
        Files.deleteIfExists(tokenStore.file());
    }

    public CompletableFuture<Void> closeRunner() {
        return runner.close();
    }

    public void rejectMain(boolean rejecting) {
        scheduler.rejectMain(rejecting);
    }

    public void rejectMainLater(boolean rejecting) {
        scheduler.rejectMainLater(rejecting);
    }

    public void rejectAsync(boolean rejecting) {
        scheduler.rejectAsync(rejecting);
    }

    public void rejectAsyncLater(boolean rejecting) {
        scheduler.rejectAsyncLater(rejecting);
    }

    public void blockNextMainSubmission(CountDownLatch entered, CountDownLatch release) {
        scheduler.blockNextMainSubmission(entered, release);
    }

    public void blockNextMainAfterSubmission(CountDownLatch entered, CountDownLatch release) {
        scheduler.blockNextMainAfterSubmission(entered, release);
    }

    public void submitThenThrowMain(boolean value) {
        scheduler.submitThenThrowMain(value);
    }

    public void submitThenThrowAsync(boolean value) {
        scheduler.submitThenThrowAsync(value);
    }

    public void submitThenThrowMainLater(boolean value) {
        scheduler.submitThenThrowMainLater(value);
    }

    public void submitThenThrowAsyncLater(boolean value) {
        scheduler.submitThenThrowAsyncLater(value);
    }

    public int rejections() {
        return scheduler.rejections();
    }

    private record LatchControl(CountDownLatch entered, CountDownLatch release) {
    }

    private record FingerprintControl(
            CountDownLatch entered,
            CountDownLatch release,
            RuntimeException failure
    ) {
    }

    /** Mutable clock with a one-shot buildResult latch outside its monitor. */
    private static final class HarnessClock extends MutableClock {
        private final AtomicReference<LatchControl> buildResultControl = new AtomicReference<>();

        private void blockBuildResult(CountDownLatch entered, CountDownLatch release) {
            buildResultControl.set(new LatchControl(entered, release));
        }

        @Override
        public long millis() {
            LatchControl control = buildResultControl.get();
            if (control != null && calledFromBuildResult()
                    && buildResultControl.compareAndSet(control, null)) {
                control.entered().countDown();
                awaitLatch(control.release());
            }
            return super.millis();
        }

        private static boolean calledFromBuildResult() {
            for (StackTraceElement element : Thread.currentThread().getStackTrace()) {
                if (element.getClassName().equals(SyncJobRunner.class.getName())
                        && element.getMethodName().equals("buildResult")) {
                    return true;
                }
            }
            return false;
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for test latch");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static Path createTempDirectory() {
        try {
            return Files.createTempDirectory("evoslabs-job-runner-");
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static ApiTypes.Snapshot snapshot() {
        ApiTypes.Snapshot snapshot = new ApiTypes.Snapshot();
        snapshot.snapshotId = "snapshot-1";
        snapshot.manifest = new ApiTypes.Manifest();
        ApiTypes.FileEntry file = new ApiTypes.FileEntry();
        file.path = SCRIPT;
        file.sha256 = "hash-1";
        file.size = 12;
        file.revision = 1;
        snapshot.files = new ArrayList<>(List.of(file));
        return snapshot;
    }

    private static ApiTypes.FileContent fileContent() {
        ApiTypes.FileContent file = new ApiTypes.FileContent();
        file.path = SCRIPT;
        file.sha256 = "hash-1";
        file.content = "key: value\n";
        file.revision = 1;
        return file;
    }

    /** API fake with deterministic asynchronous failure injection. */
    public static final class ControllableApi extends FakeEvosApi {
        private final Thread mainThread = Thread.currentThread();
        private final List<Boolean> postMainFlags = new CopyOnWriteArrayList<>();
        private final List<String> postThreadNames = new CopyOnWriteArrayList<>();
        private volatile RuntimeException snapshotFailure;
        private volatile RuntimeException filesFailure;
        private final AtomicReference<LatchControl> snapshotBlock = new AtomicReference<>();
        private final AtomicReference<LatchControl> filesBlock = new AtomicReference<>();

        @Override
        public ApiTypes.Snapshot snapshot(String token)
                throws ApiException, IOException, InterruptedException {
            LatchControl control = snapshotBlock.getAndSet(null);
            if (control != null) {
                control.entered().countDown();
                awaitLatch(control.release());
            }
            if (snapshotFailure != null) throw snapshotFailure;
            return super.snapshot(token);
        }

        @Override
        public List<ApiTypes.FileContent> files(
                String token, String snapshotId, List<String> paths)
                throws ApiException, IOException, InterruptedException {
            LatchControl control = filesBlock.getAndSet(null);
            if (control != null) {
                control.entered().countDown();
                awaitLatch(control.release());
            }
            if (filesFailure != null) throw filesFailure;
            return super.files(token, snapshotId, paths);
        }

        @Override
        public synchronized void postResult(String token, String jobId, ApiTypes.SyncResult result)
                throws ApiException, IOException, InterruptedException {
            postMainFlags.add(Thread.currentThread() == mainThread);
            postThreadNames.add(Thread.currentThread().getName());
            super.postResult(token, jobId, result);
        }

        public List<Boolean> postMainFlags() {
            return List.copyOf(postMainFlags);
        }

        public List<String> postThreadNames() {
            return List.copyOf(postThreadNames);
        }

        public void blockSnapshot(CountDownLatch entered, CountDownLatch release) {
            snapshotBlock.set(new LatchControl(entered, release));
        }

        public void blockFiles(CountDownLatch entered, CountDownLatch release) {
            filesBlock.set(new LatchControl(entered, release));
        }

        public void failSnapshot(RuntimeException failure) {
            snapshotFailure = failure;
        }

        public void failFiles(RuntimeException failure) {
            filesFailure = failure;
        }
    }

    /** A FakeSkriptBridge with thread-confinement and failure controls. */
    public static final class TrackingSkriptBridge extends FakeSkriptBridge {
        private final HarnessScheduler scheduler;
        private final List<String> offMainCalls = new CopyOnWriteArrayList<>();
        private final List<Boolean> reloadMainFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> loadedMainFlags = new CopyOnWriteArrayList<>();
        private final List<Boolean> cancelMainFlags = new CopyOnWriteArrayList<>();
        private volatile RuntimeException reloadFailure;
        private volatile RuntimeException loadedFailure;
        private final AtomicReference<LatchControl> cancelBlock = new AtomicReference<>();
        private volatile TrackingReloadHandle trackingHandle;

        private TrackingSkriptBridge(Path root, boolean modern, HarnessScheduler scheduler) {
            super(root, modern);
            this.scheduler = scheduler;
        }

        @Override
        public synchronized Set<String> loadedManagedPaths(List<String> managedPaths) {
            loadedMainFlags.add(scheduler.isMainThread());
            if (!scheduler.isMainThread()) offMainCalls.add("loadedManagedPaths");
            if (loadedFailure != null) throw loadedFailure;
            return super.loadedManagedPaths(managedPaths);
        }

        @Override
        public synchronized ReloadHandle reload(ReloadRequest request) {
            reloadMainFlags.add(scheduler.isMainThread());
            if (!scheduler.isMainThread()) offMainCalls.add("reload");
            if (reloadFailure != null) throw reloadFailure;
            ReloadHandle delegate = super.reload(request);
            TrackingReloadHandle handle = new TrackingReloadHandle(delegate);
            trackingHandle = handle;
            return handle;
        }

        private final class TrackingReloadHandle implements ReloadHandle {
            private final ReloadHandle delegate;
            private final ReportFailureFuture completion = new ReportFailureFuture();

            private TrackingReloadHandle(ReloadHandle delegate) {
                this.delegate = delegate;
                delegate.completion().whenComplete((report, failure) -> {
                    if (failure == null) completion.complete(report);
                    else completion.completeExceptionally(failure);
                });
            }

            @Override
            public CompletableFuture<ReloadReport> completion() {
                return completion;
            }

            @Override
            public void cancel() {
                cancelMainFlags.add(scheduler.isMainThread());
                LatchControl control = cancelBlock.getAndSet(null);
                if (control != null) {
                    control.entered().countDown();
                    awaitLatch(control.release());
                }
                delegate.cancel();
            }

            private void completeExceptionally(ReloadReport report, Throwable failure) {
                completion.completeExceptionally(report, failure);
            }
        }

        /** A future that can supply both an exceptional failure and its report. */
        private static final class ReportFailureFuture
                extends CompletableFuture<SkriptBridge.ReloadReport> {
            private volatile SkriptBridge.ReloadReport failureReport;

            @Override
            public CompletableFuture<SkriptBridge.ReloadReport> whenComplete(
                    BiConsumer<? super SkriptBridge.ReloadReport, ? super Throwable> action
            ) {
                return super.whenComplete((report, failure) ->
                        action.accept(failure == null ? report : failureReport, failure));
            }

            private void completeExceptionally(SkriptBridge.ReloadReport report, Throwable failure) {
                failureReport = report;
                super.completeExceptionally(failure);
            }
        }

        public List<String> offMainCalls() {
            return List.copyOf(offMainCalls);
        }

        public List<Boolean> reloadMainFlags() {
            return List.copyOf(reloadMainFlags);
        }

        public List<Boolean> loadedMainFlags() {
            return List.copyOf(loadedMainFlags);
        }

        public List<Boolean> cancelMainFlags() {
            return List.copyOf(cancelMainFlags);
        }

        public void reloadFailure(RuntimeException failure) {
            reloadFailure = failure;
        }

        public void loadedFailure(RuntimeException failure) {
            loadedFailure = failure;
        }

        public void blockNextCancel(CountDownLatch entered, CountDownLatch release) {
            cancelBlock.set(new LatchControl(entered, release));
        }

        public void completeReloadWithFailure(SkriptBridge.ReloadReport report, Throwable failure) {
            TrackingReloadHandle handle = trackingHandle;
            if (handle == null) throw new AssertionError("no reload handle exists");
            handle.completeExceptionally(report, failure);
        }
    }

    /**
     * Blocks a selected {@link Path#normalize()} call, then returns the raw
     * delegate path. PathGuard calls toAbsolutePath().normalize() before every
     * resolution, so call two is the fileSyncer.apply resolution after call one
     * in diskHashes. No filesystem operation is executed on this wrapper.
     */
    public static Path blockingNormalize(
            Path delegate,
            int blockCall,
            CountDownLatch entered,
            CountDownLatch release
    ) {
        return new BlockingNormalizePath(delegate, blockCall, entered, release);
    }

    private static final class BlockingNormalizePath implements Path {
        private final Path delegate;
        private final int blockCall;
        private final CountDownLatch entered;
        private final CountDownLatch release;
        private final AtomicInteger normalizations = new AtomicInteger();

        private BlockingNormalizePath(
                Path delegate,
                int blockCall,
                CountDownLatch entered,
                CountDownLatch release
        ) {
            this.delegate = delegate.toAbsolutePath();
            this.blockCall = blockCall;
            this.entered = entered;
            this.release = release;
        }

        @Override
        public Path toAbsolutePath() {
            return this;
        }

        @Override
        public Path normalize() {
            if (normalizations.incrementAndGet() == blockCall) {
                entered.countDown();
                awaitLatch(release);
            }
            return delegate.normalize();
        }

        private static Path unwrap(Path path) {
            return path instanceof BlockingNormalizePath wrapper ? wrapper.delegate : path;
        }

        @Override public java.nio.file.FileSystem getFileSystem() { return delegate.getFileSystem(); }
        @Override public boolean isAbsolute() { return delegate.isAbsolute(); }
        @Override public Path getRoot() { return delegate.getRoot(); }
        @Override public Path getFileName() { return delegate.getFileName(); }
        @Override public Path getParent() { return delegate.getParent(); }
        @Override public int getNameCount() { return delegate.getNameCount(); }
        @Override public Path getName(int index) { return delegate.getName(index); }
        @Override public Path subpath(int beginIndex, int endIndex) { return delegate.subpath(beginIndex, endIndex); }
        @Override public boolean startsWith(Path other) { return delegate.startsWith(unwrap(other)); }
        @Override public boolean startsWith(String other) { return delegate.startsWith(other); }
        @Override public boolean endsWith(Path other) { return delegate.endsWith(unwrap(other)); }
        @Override public boolean endsWith(String other) { return delegate.endsWith(other); }
        @Override public Path resolve(Path other) { return delegate.resolve(unwrap(other)); }
        @Override public Path resolve(String other) { return delegate.resolve(other); }
        @Override public Path resolveSibling(Path other) { return delegate.resolveSibling(unwrap(other)); }
        @Override public Path resolveSibling(String other) { return delegate.resolveSibling(other); }
        @Override public Path relativize(Path other) { return delegate.relativize(unwrap(other)); }
        @Override public URI toUri() { return delegate.toUri(); }
        @Override public Path toRealPath(LinkOption... options) throws IOException { return delegate.toRealPath(options); }
        @Override public File toFile() { return delegate.toFile(); }

        @Override
        public java.nio.file.WatchKey register(
                WatchService watcher,
                WatchEvent.Kind<?>[] events,
                WatchEvent.Modifier... modifiers
        ) throws IOException {
            return delegate.register(watcher, events, modifiers);
        }

        @Override
        public java.nio.file.WatchKey register(WatchService watcher, WatchEvent.Kind<?>... events)
                throws IOException {
            return delegate.register(watcher, events);
        }

        @Override public Iterator<Path> iterator() { return delegate.iterator(); }
        @Override public int compareTo(Path other) { return delegate.compareTo(unwrap(other)); }
        @Override public String toString() { return delegate.toString(); }
        @Override public int hashCode() { return delegate.hashCode(); }

        @Override
        public boolean equals(Object other) {
            return other instanceof Path path && delegate.equals(unwrap(path));
        }
    }

    /**
     * Manual scheduler with FakeScheduler-style explicit slices, but without
     * holding a queue lock during user code. Thread-local identity preserves
     * the fake's main/async distinction during manual drains; real workers
     * default to off-main.
     */
    public static class HarnessScheduler implements PluginScheduler {
        private final MutableClock clock;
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
        private volatile boolean submitThenThrowMain;
        private volatile boolean submitThenThrowAsync;
        private volatile boolean submitThenThrowMainLater;
        private volatile boolean submitThenThrowAsyncLater;
        private final AtomicInteger rejectionCount = new AtomicInteger();
        private final AtomicReference<LatchControl> beforeMainSubmission = new AtomicReference<>();
        private final AtomicReference<LatchControl> afterMainSubmission = new AtomicReference<>();

        private HarnessScheduler(MutableClock clock) {
            this.clock = clock;
        }

        @Override
        public boolean isMainThread() {
            return mainIdentity.get();
        }

        @Override
        public Handle runOnMain(Runnable task) {
            awaitSubmission(beforeMainSubmission);
            if (rejectMain) throw rejection();
            Handle handle = schedule(task, 0L, true);
            awaitSubmission(afterMainSubmission);
            if (submitThenThrowMain) throw rejection();
            return handle;
        }

        @Override
        public Handle runAsync(Runnable task) {
            if (rejectAsync) throw rejection();
            Handle handle = schedule(task, 0L, false);
            if (submitThenThrowAsync) throw rejection();
            return handle;
        }

        @Override
        public Handle runOnMainLater(Runnable task, long delayMs) {
            if (rejectMainLater) throw rejection();
            Handle handle = schedule(task, delayMs, true);
            if (submitThenThrowMainLater) throw rejection();
            return handle;
        }

        @Override
        public Handle runAsyncLater(Runnable task, long delayMs) {
            if (rejectAsyncLater) throw rejection();
            Handle handle = schedule(task, delayMs, false);
            if (submitThenThrowAsyncLater) throw rejection();
            return handle;
        }

        @Override
        public Handle runAsyncTimer(Runnable task, long initialDelayMs, long periodMs) {
            if (rejectAsyncLater) throw rejection();
            if (periodMs <= 0L) throw new IllegalArgumentException("periodMs must be positive");
            return schedule(task, initialDelayMs, periodMs, false);
        }

        private synchronized Handle schedule(Runnable task, long delayMs, boolean main) {
            return schedule(task, delayMs, 0L, main);
        }

        private synchronized Handle schedule(Runnable task, long delayMs, long periodMs, boolean main) {
            ScheduledTask scheduled = new ScheduledTask(
                    nextId++, task, clock.millis() + Math.max(0L, delayMs), periodMs, main);
            tasks.add(scheduled);
            return scheduled;
        }

        private static void awaitSubmission(AtomicReference<LatchControl> reference) {
            LatchControl control = reference.get();
            if (control != null && reference.compareAndSet(control, null)) {
                control.entered().countDown();
                awaitLatch(control.release());
            }
        }

        private IllegalStateException rejection() {
            rejectionCount.incrementAndGet();
            return new IllegalStateException("scheduler rejected task");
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

        /** Current-slice alias only; deliberately not a full time drain. */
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
                        if (next == null
                                || candidate.dueMs < next.dueMs
                                || (candidate.dueMs == next.dueMs && candidate.id < next.id)) {
                            next = candidate;
                        }
                    }
                    if (next == null) return;
                    if (next.periodMs > 0L) next.dueMs = clock.millis() + next.periodMs;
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

        public synchronized int pendingTaskCount() {
            int count = 0;
            for (ScheduledTask task : tasks) {
                if (!task.cancelled && !task.done) count++;
            }
            return count;
        }

        public synchronized int pendingMainTaskCount() {
            return pendingCount(true);
        }

        public synchronized int pendingAsyncTaskCount() {
            return pendingCount(false);
        }

        private int pendingCount(boolean main) {
            int count = 0;
            for (ScheduledTask task : tasks) {
                if (!task.cancelled && !task.done && task.main == main) count++;
            }
            return count;
        }

        public synchronized boolean hasDueTasks() {
            long now = clock.millis();
            for (ScheduledTask task : tasks) {
                if (!task.cancelled && !task.done && task.dueMs <= now) return true;
            }
            return false;
        }

        public synchronized boolean hasPendingTasks() {
            return pendingTaskCount() != 0;
        }

        public synchronized void cancelAll() {
            for (ScheduledTask task : tasks) task.cancel();
        }

        /** Cancel currently due async work without running it or advancing time. */
        public synchronized void cancelDueAsyncTasks() {
            long now = clock.millis();
            for (ScheduledTask task : tasks) {
                if (!task.main && !task.done && !task.cancelled && task.dueMs <= now) {
                    task.cancel();
                }
            }
        }

        /** Cancel every pending async task, including future delayed work. */
        public synchronized void cancelPendingAsyncTasks() {
            for (ScheduledTask task : tasks) {
                if (!task.main && !task.done && !task.cancelled) task.cancel();
            }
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

        public void blockNextMainSubmission(CountDownLatch entered, CountDownLatch release) {
            beforeMainSubmission.set(new LatchControl(entered, release));
        }

        public void blockNextMainAfterSubmission(CountDownLatch entered, CountDownLatch release) {
            afterMainSubmission.set(new LatchControl(entered, release));
        }

        public void submitThenThrowMain(boolean value) {
            submitThenThrowMain = value;
        }

        public void submitThenThrowAsync(boolean value) {
            submitThenThrowAsync = value;
        }

        public void submitThenThrowMainLater(boolean value) {
            submitThenThrowMainLater = value;
        }

        public void submitThenThrowAsyncLater(boolean value) {
            submitThenThrowAsyncLater = value;
        }

        public int rejections() {
            return rejectionCount.get();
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
                cancelled = true;
            }

            @Override
            public boolean isCancelled() {
                return cancelled;
            }
        }
    }
}
