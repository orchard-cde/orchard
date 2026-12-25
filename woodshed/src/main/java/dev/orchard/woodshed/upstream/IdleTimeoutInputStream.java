package dev.orchard.woodshed.upstream;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Closes the underlying stream when a single read waits longer than the timeout. The clock runs only
 * inside a read, so a slow consumer does not count against upstream.
 */
final class IdleTimeoutInputStream extends InputStream {

    private final InputStream in;
    private final Duration timeout;
    private final ScheduledExecutorService timer;
    private volatile boolean timedOut;

    IdleTimeoutInputStream(InputStream in, Duration timeout, ScheduledExecutorService timer) {
        this.in = in;
        this.timeout = timeout;
        this.timer = timer;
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
    public int read(byte[] buffer, int offset, int length) throws IOException {
        throwIfTimedOut();
        ScheduledFuture<?> watchdog;
        try {
            watchdog = timer.schedule(this::abort, timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            throw new IOException("upstream client is closed", e);
        }
        try {
            int read = in.read(buffer, offset, length);
            // Closing the stream can end a blocked read with -1, which must not pass for the end of the body.
            throwIfTimedOut();
            return read;
        } catch (IOException e) {
            throwIfTimedOut();
            throw e;
        } finally {
            watchdog.cancel(false);
        }
    }

    @Override
    public int available() throws IOException {
        return in.available();
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    private void abort() {
        timedOut = true;
        try {
            in.close();
        } catch (IOException ignored) {
            // The blocked reader reports the timeout.
        }
    }

    private void throwIfTimedOut() throws HttpTimeoutException {
        if (timedOut) {
            throw new HttpTimeoutException("no bytes from upstream within " + timeout);
        }
    }
}
