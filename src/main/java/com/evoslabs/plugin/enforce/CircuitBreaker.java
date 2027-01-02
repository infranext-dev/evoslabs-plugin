package com.evoslabs.plugin.enforce;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Destructive-operation circuit breaker: fixed per-server-hour budgets.
 *
 * <p>Limits are 10 jar writes/removals, 30 commands, 5 privilege actions and
 * 3 restarts in any rolling hour. State can be snapshotted and restored so a
 * restart cannot reset the restart budget.</p>
 */
public final class CircuitBreaker {
    public static final long WINDOW_MS = 3_600_000L;

    public enum Category {
        JAR(10),
        COMMAND(30),
        PRIVILEGE(5),
        RESTART(3);

        private final int limit;

        Category(int limit) {
            this.limit = limit;
        }

        public int limit() {
            return limit;
        }
    }

    private final Map<Category, Deque<Long>> events = new LinkedHashMap<>();
    private final LongSupplier clock;
    private Runnable onMutation = () -> { };

    public CircuitBreaker(LongSupplier clock) {
        this.clock = clock;
        for (Category category : Category.values()) {
            events.put(category, new ArrayDeque<>());
        }
    }

    public void onMutation(Runnable listener) {
        this.onMutation = listener == null ? () -> { } : listener;
    }

    public static Category categoryFor(OperationType type) {
        return switch (type) {
            case JAR_WRITE_MARKETPLACE, JAR_WRITE_DEPLOY, JAR_DELETE -> Category.JAR;
            case COMMAND -> Category.COMMAND;
            case PRIVILEGE -> Category.PRIVILEGE;
            case RESTART -> Category.RESTART;
            case FILE_READ, FILE_WRITE, FILE_DELETE, SECRET_SET -> null;
        };
    }

    /** Atomically checks the budget and, when allowed, records one event. */
    public Decision tryAcquire(Category category) {
        if (category == null) return Decision.allow();
        synchronized (this) {
            long now = clock.getAsLong();
            prune(category, now);
            Deque<Long> queue = events.get(category);
            if (queue.size() >= category.limit()) {
                long oldest = queue.peekFirst();
                long retryAfter = Math.max(1L, oldest + WINDOW_MS - now);
                return Decision.deny(
                        "CIRCUIT_BREAKER_OPEN",
                        "circuit breaker open for " + category.name().toLowerCase()
                                + ": limit " + category.limit() + " per server-hour reached",
                        retryAfter);
            }
            queue.addLast(now);
        }
        onMutation.run();
        return Decision.allow();
    }

    public synchronized int count(Category category) {
        prune(category, clock.getAsLong());
        return events.get(category).size();
    }

    public synchronized void reset() {
        for (Deque<Long> queue : events.values()) queue.clear();
    }

    /** Snapshot of retained event timestamps, for persistence across restarts. */
    public synchronized Map<Category, List<Long>> snapshot() {
        long now = clock.getAsLong();
        Map<Category, List<Long>> copy = new LinkedHashMap<>();
        for (Category category : Category.values()) {
            prune(category, now);
            copy.put(category, List.copyOf(events.get(category)));
        }
        return copy;
    }

    public synchronized void restore(Map<Category, List<Long>> stored) {
        if (stored == null) return;
        long now = clock.getAsLong();
        for (Category category : Category.values()) {
            Deque<Long> queue = events.get(category);
            queue.clear();
            List<Long> list = stored.get(category);
            if (list == null) continue;
            for (Long timestamp : list) {
                if (timestamp != null && timestamp > now - WINDOW_MS) {
                    queue.addLast(timestamp);
                }
            }
        }
    }

    private void prune(Category category, long now) {
        Deque<Long> queue = events.get(category);
        while (!queue.isEmpty() && queue.peekFirst() <= now - WINDOW_MS) {
            queue.removeFirst();
        }
    }
}
