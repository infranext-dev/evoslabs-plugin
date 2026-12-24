package com.evoslabs.plugin.util;

/** Scheduler boundary used by plugin services and deterministic tests. */
public interface PluginScheduler {
    boolean isMainThread();

    Handle runOnMain(Runnable task);

    Handle runAsync(Runnable task);

    Handle runOnMainLater(Runnable task, long delayMs);

    Handle runAsyncLater(Runnable task, long delayMs);

    Handle runAsyncTimer(Runnable task, long initialDelayMs, long periodMs);

    /**
     * Whether a rejected submission was enqueued before the exception was thrown.
     * False means rejection before enqueue, as with the existing Bukkit adapter.
     * An adapter that enqueues before throwing must override this and return true.
     */
    default boolean wasSubmitted(RuntimeException rejection) {
        return false;
    }

    interface Handle {
        void cancel();

        boolean isCancelled();
    }
}
