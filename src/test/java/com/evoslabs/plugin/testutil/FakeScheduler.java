package com.evoslabs.plugin.testutil;

import com.evoslabs.plugin.util.PluginScheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A manual scheduler. Tasks run only when one of the run methods is called;
 * advancing time never starts a thread or executes work implicitly.
 */
public class FakeScheduler implements PluginScheduler {

    private final MutableClock clock;
    private final List<ScheduledTask> tasks = new ArrayList<>();
    private long nextId;
    private boolean mainThread = true;

    public FakeScheduler() {
        this(new MutableClock());
    }

    public FakeScheduler(MutableClock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public MutableClock clock() {
        return clock;
    }

    @Override
    public synchronized boolean isMainThread() {
        return mainThread;
    }

    /** Select the thread identity observed by code calling isMainThread(). */
    public synchronized void setMainThread(boolean mainThread) {
        this.mainThread = mainThread;
    }

    @Override
    public synchronized Handle runOnMain(Runnable task) {
        return schedule(task, 0L, 0L, true);
    }

    @Override
    public synchronized Handle runAsync(Runnable task) {
        return schedule(task, 0L, 0L, false);
    }

    @Override
    public synchronized Handle runOnMainLater(Runnable task, long delayMs) {
        return schedule(task, delayMs, 0L, true);
    }

    @Override
    public synchronized Handle runAsyncLater(Runnable task, long delayMs) {
        return schedule(task, delayMs, 0L, false);
    }

    @Override
    public synchronized Handle runAsyncTimer(Runnable task, long initialDelayMs, long periodMs) {
        if (periodMs <= 0L) throw new IllegalArgumentException("periodMs must be positive");
        return schedule(task, initialDelayMs, periodMs, false);
    }

    private Handle schedule(Runnable task, long delayMs, long periodMs, boolean main) {
        ScheduledTask scheduled = new ScheduledTask(
                nextId++, Objects.requireNonNull(task, "task"),
                clock.millis() + delayMs, periodMs, main);
        tasks.add(scheduled);
        return scheduled;
    }

    /** Advance the shared clock without running any task. */
    public void advanceTime(long millis) {
        clock.advance(millis);
    }

    /** Run all currently due main tasks, including work they schedule. */
    public synchronized void runMainTasks() {
        runDue(true);
    }

    /** Run all currently due async tasks, including work they schedule. */
    public synchronized void runAsyncTasks() {
        runDue(false);
    }

    /** Run all currently due tasks, including work they schedule. */
    public synchronized void runDueTasks() {
        runDue(null);
    }

    /** Alias for runDueTasks() for harnesses that drain the current time slice. */
    public synchronized void runAllTasks() {
        runDue(null);
    }

    private void runDue(Boolean mainFilter) {
        while (true) {
            ScheduledTask next = null;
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

            if (next.periodMs > 0L) {
                // Fixed-delay execution avoids an unbounded catch-up loop after
                // a large manual clock advance.
                next.dueMs = now + next.periodMs;
            } else {
                next.done = true;
            }
            boolean previousMainThread = mainThread;
            mainThread = next.main;
            try {
                next.task.run();
            } finally {
                mainThread = previousMainThread;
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

    public synchronized boolean hasPendingTasks() {
        return pendingTaskCount() != 0;
    }

    public synchronized void cancelAll() {
        for (ScheduledTask task : tasks) task.cancel();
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
