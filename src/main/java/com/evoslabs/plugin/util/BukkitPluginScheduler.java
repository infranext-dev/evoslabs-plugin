package com.evoslabs.plugin.util;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

/** Bukkit scheduler adapter; all delays at this boundary are milliseconds. */
public final class BukkitPluginScheduler implements PluginScheduler {

    private final Plugin plugin;

    public BukkitPluginScheduler(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean isMainThread() {
        return Bukkit.isPrimaryThread();
    }

    @Override
    public Handle runOnMain(Runnable task) {
        return handle(Bukkit.getScheduler().runTask(plugin, task));
    }

    @Override
    public Handle runAsync(Runnable task) {
        return handle(Bukkit.getScheduler().runTaskAsynchronously(plugin, task));
    }

    @Override
    public Handle runOnMainLater(Runnable task, long delayMs) {
        return handle(Bukkit.getScheduler().runTaskLater(plugin, task, ticks(delayMs)));
    }

    @Override
    public Handle runAsyncLater(Runnable task, long delayMs) {
        return handle(Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, task, ticks(delayMs)));
    }

    @Override
    public Handle runAsyncTimer(Runnable task, long initialDelayMs, long periodMs) {
        return handle(Bukkit.getScheduler().runTaskTimerAsynchronously(
                plugin, task, ticks(initialDelayMs), ticks(periodMs)));
    }

    private static long ticks(long ms) {
        return (long) Math.ceil(ms / 50.0);
    }

    private static Handle handle(BukkitTask task) {
        return new Handle() {
            @Override
            public void cancel() {
                task.cancel();
            }

            @Override
            public boolean isCancelled() {
                return task.isCancelled();
            }
        };
    }
}
