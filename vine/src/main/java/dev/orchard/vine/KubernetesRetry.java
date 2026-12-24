package dev.orchard.vine;

import io.kubernetes.client.openapi.ApiException;
import org.springframework.core.retry.RetryException;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.util.backoff.BackOffExecution;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Repeats a Kubernetes API call that may safely be made again. */
public final class KubernetesRetry {

    private static final int RETRIES = 5;
    private static final Duration FIRST_DELAY = Duration.ofMillis(100);
    /** No wait starts that would take a call past this. */
    private static final Duration BUDGET = Duration.ofSeconds(8);

    private KubernetesRetry() {
    }

    /** A call to the API server. */
    @FunctionalInterface
    public interface Call<T, E extends Exception> {
        T execute() throws E;
    }

    /**
     * Makes {@code call}, repeating it while that is safe. A throttled call (429) was not acted on, so any
     * may be repeated; after a server error or a broken connection only a {@code repeatable} one is, which
     * a create or an exec is not. A refusal is an {@link ApiException}, thrown or as the cause of what is.
     */
    @SuppressWarnings("unchecked") // only the call's own exceptions, or unchecked ones, can reach the catch
    public static <T, E extends Exception> T send(Call<T, E> call, boolean repeatable) throws E {
        AtomicReference<ApiException> last = new AtomicReference<>();
        RetryPolicy policy = RetryPolicy.builder()
            .predicate(failure -> {
                ApiException refusal = failure instanceof ApiException direct ? direct
                    : failure.getCause() instanceof ApiException wrapped ? wrapped : null;
                last.set(refusal);
                return refusal != null && worthRepeating(refusal, repeatable);
            })
            .backOff(() -> backOff(last))
            .timeout(BUDGET)
            .build();
        try {
            return new RetryTemplate(policy).execute(call::execute);
        } catch (RetryException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw (E) e.getCause();
        }
    }

    private static boolean worthRepeating(ApiException refusal, boolean repeatable) {
        if (refusal.getCode() == 429) {
            return true;
        }
        // A timeout is not repeated: asking again would only hold the caller as long again
        return repeatable && (refusal.getCode() >= 500
            || refusal.getCause() instanceof IOException && !(refusal.getCause() instanceof InterruptedIOException));
    }

    /** Doubling, but no less than the server asks for in {@code Retry-After} seconds. */
    private static BackOffExecution backOff(AtomicReference<ApiException> last) {
        int[] retry = {0};
        return () -> {
            if (retry[0] == RETRIES) {
                return BackOffExecution.STOP;
            }
            long delay = FIRST_DELAY.toMillis() << retry[0]++;
            var headers = last.get().getResponseHeaders();
            List<String> asked = headers == null ? null : headers.get("Retry-After");
            return asked != null && asked.getFirst().matches("\\d{1,9}")
                ? Math.max(delay, Duration.ofSeconds(Long.parseLong(asked.getFirst())).toMillis())
                : delay;
        };
    }
}
