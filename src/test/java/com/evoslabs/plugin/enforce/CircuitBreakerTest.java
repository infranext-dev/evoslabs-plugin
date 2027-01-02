package com.evoslabs.plugin.enforce;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CircuitBreakerTest {
    @TempDir
    Path temp;

    @Test
    void enforcesPerHourBudgetsForEachCategory() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        CircuitBreaker breaker = new CircuitBreaker(clock::get);
        for (int i = 0; i < 10; i++) assertTrue(breaker.tryAcquire(CircuitBreaker.Category.JAR).allowed());
        Decision jar = breaker.tryAcquire(CircuitBreaker.Category.JAR);
        assertFalse(jar.allowed());
        assertEquals("CIRCUIT_BREAKER_OPEN", jar.code());
        assertEquals(10, breaker.count(CircuitBreaker.Category.JAR));

        for (int i = 0; i < 30; i++) assertTrue(breaker.tryAcquire(CircuitBreaker.Category.COMMAND).allowed());
        assertFalse(breaker.tryAcquire(CircuitBreaker.Category.COMMAND).allowed());

        for (int i = 0; i < 5; i++) assertTrue(breaker.tryAcquire(CircuitBreaker.Category.PRIVILEGE).allowed());
        assertFalse(breaker.tryAcquire(CircuitBreaker.Category.PRIVILEGE).allowed());

        for (int i = 0; i < 3; i++) assertTrue(breaker.tryAcquire(CircuitBreaker.Category.RESTART).allowed());
        Decision restart = breaker.tryAcquire(CircuitBreaker.Category.RESTART);
        assertFalse(restart.allowed());
        assertTrue(restart.retryAfterMs() > 0);
    }

    @Test
    void windowRollsOverAfterOneHour() {
        AtomicLong clock = new AtomicLong(5_000_000L);
        CircuitBreaker breaker = new CircuitBreaker(clock::get);
        for (int i = 0; i < 3; i++) assertTrue(breaker.tryAcquire(CircuitBreaker.Category.RESTART).allowed());
        assertFalse(breaker.tryAcquire(CircuitBreaker.Category.RESTART).allowed());
        clock.addAndGet(CircuitBreaker.WINDOW_MS);
        assertTrue(breaker.tryAcquire(CircuitBreaker.Category.RESTART).allowed());
        assertEquals(1, breaker.count(CircuitBreaker.Category.RESTART));
    }

    @Test
    void persistedStateSurvivesRestart() throws Exception {
        AtomicLong clock = new AtomicLong(9_000_000L);
        CircuitBreakerStore store = new CircuitBreakerStore(temp);
        CircuitBreaker first = store.load(clock::get);
        first.onMutation(() -> store.save(first));
        for (int i = 0; i < 3; i++) assertTrue(first.tryAcquire(CircuitBreaker.Category.RESTART).allowed());

        CircuitBreaker reopened = store.load(clock::get);
        assertFalse(reopened.tryAcquire(CircuitBreaker.Category.RESTART).allowed());
        assertEquals(3, reopened.count(CircuitBreaker.Category.RESTART));
        clock.addAndGet(CircuitBreaker.WINDOW_MS + 1);
        assertTrue(reopened.tryAcquire(CircuitBreaker.Category.RESTART).allowed());
    }

    @Test
    void categoriesAreIndependent() {
        AtomicLong clock = new AtomicLong(100L);
        CircuitBreaker breaker = new CircuitBreaker(clock::get);
        for (int i = 0; i < 30; i++) breaker.tryAcquire(CircuitBreaker.Category.COMMAND);
        assertFalse(breaker.tryAcquire(CircuitBreaker.Category.COMMAND).allowed());
        assertTrue(breaker.tryAcquire(CircuitBreaker.Category.JAR).allowed());
        assertTrue(breaker.tryAcquire(CircuitBreaker.Category.PRIVILEGE).allowed());
    }
}
