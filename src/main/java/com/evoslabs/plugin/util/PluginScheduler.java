package com.evoslabs.plugin.util;

/** Scheduler boundary used by plugin services and deterministic tests. */
public interface PluginScheduler {
    boolean isMainThread();

    Handle runOnMain(Runnable task);

    Handle runAsync(Runnable task);

    Handle runOnMainLater(Runnable task, long delayMs);

    Handle runAsyncLater(Runnable task, long delayMs);

    Handle runAsyncTimer(Runnable task, long initialDelayMs, long periodMs);

    interface Handle {
        void cancel();

        boolean isCancelled();
    }
}
