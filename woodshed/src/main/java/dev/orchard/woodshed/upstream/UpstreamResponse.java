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

    @Override
    public void close() throws IOException {
        body.close();
    }
}
