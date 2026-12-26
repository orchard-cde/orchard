package dev.orchard.woodshed.upstream;

import java.io.IOException;

/**
 * Upstream answered, but with a redirect or token response that cannot be used. Unlike other
 * {@link IOException}s from {@link UpstreamClient}, this does not mean upstream is unavailable.
 */
public final class UnusableResponseException extends IOException {

    UnusableResponseException(String message) {
        super(message);
    }

    UnusableResponseException(String message, Throwable cause) {
        super(message, cause);
    }
}
