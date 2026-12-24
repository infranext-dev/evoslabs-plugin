package com.evoslabs.plugin.testutil;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;

/** A manually advanced clock for deterministic tests. */
public class MutableClock extends Clock {

    private long nowMillis;
    private final ZoneId zone;

    public MutableClock() {
        this(0L, ZoneOffset.UTC);
    }

    public MutableClock(long initialMillis) {
        this(initialMillis, ZoneOffset.UTC);
    }

    public MutableClock(long initialMillis, ZoneId zone) {
        this.nowMillis = initialMillis;
        this.zone = Objects.requireNonNull(zone, "zone");
    }

    public synchronized void setMillis(long millis) {
        nowMillis = millis;
    }

    public synchronized void advance(long millis) {
        nowMillis += millis;
    }

    public void advance(Duration duration) {
        advance(Objects.requireNonNull(duration, "duration").toMillis());
    }

    @Override
    public synchronized long millis() {
        return nowMillis;
    }

    @Override
    public synchronized Instant instant() {
        return Instant.ofEpochMilli(nowMillis);
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public MutableClock withZone(ZoneId zone) {
        return new MutableClock(millis(), zone);
    }
}
