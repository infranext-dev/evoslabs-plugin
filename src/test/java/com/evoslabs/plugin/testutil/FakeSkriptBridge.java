package com.evoslabs.plugin.testutil;

import com.evoslabs.plugin.skript.SkriptBridge;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** A controllable, no-server Skript bridge fake for deterministic runner tests. */
public class FakeSkriptBridge implements SkriptBridge {

    private final Path managedRoot;
    private final boolean modern;
    private final List<ReloadRequest> requests = new ArrayList<>();

    private Set<String> loadedPaths = Set.of();
    private ReloadReport nextReport;
    private ReloadReport lastReport;
    private CompletableFuture<ReloadReport> completion = new CompletableFuture<>();
    private FakeReloadHandle lastHandle;
    private boolean autoComplete;
    private int cancelCount;

    public FakeSkriptBridge(boolean modern) {
        this(null, modern);
    }

    public FakeSkriptBridge(Path managedRoot, boolean modern) {
        this.managedRoot = managedRoot;
        this.modern = modern;
    }

    @Override
    public boolean available() {
        return true;
    }

    @Override
    public String version() {
        return "fake";
    }

    @Override
    public Path managedRoot() {
        return managedRoot;
    }

    @Override
    public synchronized Set<String> loadedManagedPaths(List<String> managedPaths) {
        return modern ? loadedPaths : null;
    }

    @Override
    public synchronized ReloadHandle reload(ReloadRequest request) {
        requests.add(request);
        lastReport = nextReport != null ? nextReport : new ReloadReport(
                true,
                request.fullReload(),
                List.of(),
                Set.copyOf(request.allManaged()),
                modern
        );
        nextReport = null;
        completion = new CompletableFuture<>();
        lastHandle = new FakeReloadHandle(this, completion, modern);
        if (!modern || autoComplete) completion.complete(lastReport);
        return lastHandle;
    }

    @Override
    public boolean modernApi() {
        return modern;
    }

    public synchronized void loadedPaths(Set<String> paths) {
        loadedPaths = Set.copyOf(paths);
    }

    public synchronized void nextReport(ReloadReport report) {
        nextReport = report;
    }

    /** Complete modern reloads immediately, or retain the legacy completed-handle behavior. */
    public synchronized void autoComplete(boolean autoComplete) {
        this.autoComplete = autoComplete;
    }

    public synchronized List<ReloadRequest> requests() {
        return List.copyOf(requests);
    }

    public synchronized ReloadRequest lastRequest() {
        return requests.isEmpty() ? null : requests.get(requests.size() - 1);
    }

    public synchronized CompletableFuture<ReloadReport> reloadCompletion() {
        return completion;
    }

    public synchronized ReloadReport lastReport() {
        return lastReport;
    }

    public synchronized int cancelCount() {
        return cancelCount;
    }

    public synchronized boolean isCancelled() {
        return lastHandle != null && lastHandle.cancelled;
    }

    public void completeReloadSuccessfully() {
        ReloadReport report;
        CompletableFuture<ReloadReport> future;
        synchronized (this) {
            report = lastReport;
            future = completion;
        }
        future.complete(report);
    }

    public void completeReload(ReloadReport report) {
        CompletableFuture<ReloadReport> future;
        synchronized (this) {
            lastReport = report;
            future = completion;
        }
        future.complete(report);
    }

    public void failReload(Throwable throwable) {
        CompletableFuture<ReloadReport> future;
        synchronized (this) {
            future = completion;
        }
        future.completeExceptionally(throwable);
    }

    private static final class FakeReloadHandle implements ReloadHandle {
        private final FakeSkriptBridge owner;
        private final CompletableFuture<ReloadReport> completion;
        private final boolean cancellationSupported;
        private boolean cancelled;

        private FakeReloadHandle(
                FakeSkriptBridge owner,
                CompletableFuture<ReloadReport> completion,
                boolean cancellationSupported
        ) {
            this.owner = owner;
            this.completion = completion;
            this.cancellationSupported = cancellationSupported;
        }

        @Override
        public CompletableFuture<ReloadReport> completion() {
            return completion;
        }

        @Override
        public void cancel() {
            synchronized (owner) {
                if (!cancellationSupported || cancelled) return;
                cancelled = true;
                owner.cancelCount++;
            }
        }
    }
}
