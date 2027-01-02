package org.orchard.woodshed;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * A clock that moves only when told to, or by {@link #step} on every reading, so that whatever is timed
 * appears to take that long.
 */
public final class SteppingClock extends Clock {

    private Instant now = Instant.parse("2026-01-01T00:00:00Z");
    private volatile Duration step = Duration.ZERO;

    public synchronized void advance(Duration duration) {
        now = now.plus(duration);
    }

    public void step(Duration duration) {
        step = duration;
    }

    @Override
    public synchronized Instant instant() {
        now = now.plus(step);
        return now;
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }
}
