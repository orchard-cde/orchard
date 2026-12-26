package dev.orchard.woodshed.upstream;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;

/**
 * An upstream answer of any status. Reading {@code body} throws {@link java.net.http.HttpTimeoutException}
 * when upstream sends nothing for the idle-read timeout, and {@link IOException} when it cuts the body off.
 * The caller must close the response.
 */
public record UpstreamResponse(int status, HttpHeaders headers, InputStream body) implements AutoCloseable {

    /** The status to answer a client with when this is not the answer that was wanted. */
    public int failureStatus() {
        int mapped = status >= 400 ? status : 502;
        // containerd retries a 429 on the same host at once, several times over.
        return mapped == 429 ? 503 : mapped;
    }

    /** The Retry-After header to pass on, or null. */
    public String retryAfter() {
        return headers.firstValue("Retry-After").orElse(null);
    }

    @Override
    public void close() throws IOException {
        body.close();
    }
}
