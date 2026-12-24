package dev.orchard.vine;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;

/**
 * Repeats a request that may safely be sent again. A throttled one (429) was not acted on, so any may
 * be; after a server error or a broken connection only a read or a delete is, and never an exec, whose
 * upgrade is a {@code GET} that starts a process.
 */
final class RetryInterceptor implements Interceptor {

    private static final int RETRIES = 5;
    private static final Duration FIRST_DELAY = Duration.ofMillis(100);
    /** The attempts and the waits between them; no retry starts that would take a request past this. */
    private static final Duration BUDGET = Duration.ofSeconds(8);

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        boolean repeatable = request.header("Upgrade") == null
            && ("GET".equals(request.method()) || "DELETE".equals(request.method()));
        long started = System.nanoTime();
        for (int retry = 0; ; retry++) {
            Response response = null;
            IOException failure = null;
            try {
                response = chain.proceed(request);
                if (response.code() != 429 && !(repeatable && response.code() >= 500)) {
                    return response;
                }
            } catch (InterruptedIOException e) {
                // timed out or interrupted: asking again would only hold the caller as long again
                throw e;
            } catch (IOException e) {
                if (!repeatable || chain.call().isCanceled()) {
                    throw e;
                }
                failure = e;
            }
            Duration delay = delay(retry, response);
            if (retry == RETRIES || delay.plusNanos(System.nanoTime() - started).compareTo(BUDGET) > 0) {
                if (response != null) {
                    return response;
                }
                throw failure;
            }
            if (response != null) {
                response.close();
            }
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted while waiting to repeat a request");
            }
            if (chain.call().isCanceled()) {
                throw new IOException("Canceled");
            }
        }
    }

    /** Doubling, but no less than the server asks for in {@code Retry-After} seconds. */
    private static Duration delay(int retry, Response response) {
        Duration backoff = FIRST_DELAY.multipliedBy(1L << retry);
        String asked = response == null ? null : response.header("Retry-After");
        if (asked == null || !asked.matches("\\d{1,9}")) {
            return backoff;
        }
        Duration retryAfter = Duration.ofSeconds(Long.parseLong(asked));
        return retryAfter.compareTo(backoff) > 0 ? retryAfter : backoff;
    }
}
