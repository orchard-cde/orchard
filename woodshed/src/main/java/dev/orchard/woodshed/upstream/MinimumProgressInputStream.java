package dev.orchard.woodshed.upstream;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.OptionalLong;

/**
 * Fails an upstream body that arrives too slowly, which the idle-read timeout does not catch: once a window's
 * worth of time has passed, the last window must have brought the required bytes unless the body is complete.
 * Only time spent inside a read counts, so a slow consumer is not held against upstream. Checked as each read
 * returns; the idle-read timeout bounds a read that does not.
 */
public final class MinimumProgressInputStream extends InputStream {

    public static final Duration WINDOW = Duration.ofSeconds(60);

    private final InputStream in;
    private final Clock clock;
    private final long required;
    private final OptionalLong length;
    /** The arrivals that make up the current window, oldest first. */
    private final Deque<Arrival> arrivals = new ArrayDeque<>();
    private Duration waited = Duration.ZERO;
    private long inWindow;
    private long total;

    /**
     * @param required bytes each window must bring; {@link Long#MAX_VALUE} limits the whole body to one window
     * @param length the declared length of the body, if any
     */
    public MinimumProgressInputStream(InputStream in, Clock clock, long required, OptionalLong length) {
        this.in = in;
        this.clock = clock;
        this.required = required;
        this.length = length;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int read;
        do {
            read = read(one, 0, 1);
        } while (read == 0);
        return read < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] buffer, int offset, int count) throws IOException {
        Instant before = clock.instant();
        int read = in.read(buffer, offset, count);
        if (read >= 0) {
            record(Duration.between(before, clock.instant()), read);
        }
        return read;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    private void record(Duration took, int bytes) throws HttpTimeoutException {
        waited = waited.plus(took);
        arrivals.addLast(new Arrival(waited, bytes));
        inWindow += bytes;
        total += bytes;
        Duration start = waited.minus(WINDOW);
        // Dropped once outside the window, or once the newer ones are enough without it.
        for (Arrival oldest = arrivals.peekFirst();
                oldest != null && (oldest.at().compareTo(start) <= 0 || inWindow - oldest.bytes() >= required);
                oldest = arrivals.peekFirst()) {
            arrivals.removeFirst();
            inWindow -= oldest.bytes();
        }
        boolean complete = length.isPresent() && total >= length.getAsLong();
        if (!complete && !start.isNegative() && inWindow < required) {
            throw new HttpTimeoutException("upstream is too slow: " + inWindow + " bytes in " + WINDOW);
        }
    }

    private record Arrival(Duration at, long bytes) {
    }
}
