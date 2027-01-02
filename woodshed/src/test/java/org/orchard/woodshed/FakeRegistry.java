package org.orchard.woodshed;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Scriptable in-process upstream registry. Thread-safe: every request is served on its own virtual
 * thread, and routes may be changed while requests are in flight. Paths are raw request paths without
 * the query, for example {@code /v2/library/ubuntu/blobs/sha256:...}; unscripted paths answer 404.
 */
public final class FakeRegistry implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final CountDownLatch closing = new CountDownLatch(1);
    /** Counted down when a write to a response fails because the client has gone. */
    private final CountDownLatch clientGone = new CountDownLatch(1);
    private final Map<String, Function<RecordedRequest, Reply>> routes = new ConcurrentHashMap<>();
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();

    private FakeRegistry() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 128);
        server.setExecutor(executor);
        server.createContext("/", this::serve);
        server.start();
    }

    public static FakeRegistry start() throws IOException {
        return new FakeRegistry();
    }

    public URI url() {
        InetSocketAddress address = server.getAddress();
        String host = address.getAddress().getHostAddress();
        return URI.create("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + address.getPort());
    }

    /** Answers {@code path} with the replies in order; the last one repeats. Replaces earlier scripting. */
    public void stub(String path, Reply... replies) {
        List<Reply> script = List.of(replies);
        AtomicInteger next = new AtomicInteger();
        routes.put(path, request -> script.get(Math.min(next.getAndIncrement(), script.size() - 1)));
    }

    /** Answers {@code path} with whatever the handler returns; it must be safe to call concurrently. */
    /** Whether a client has dropped a response this registry was still sending, within the timeout. */
    public boolean awaitClientGone(Duration timeout) throws InterruptedException {
        return clientGone.await(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    public void handle(String path, Function<RecordedRequest, Reply> handler) {
        routes.put(path, handler);
    }

    /** Requests in arrival order, recorded before any scripted delay. */
    public List<RecordedRequest> requests() {
        return List.copyOf(requests);
    }

    public List<RecordedRequest> requests(String path) {
        return requests.stream().filter(request -> request.path().equals(path)).toList();
    }

    /** One entry per request to {@code path}; null where the header was absent. */
    public List<String> headerValues(String path, String name) {
        return requests(path).stream().map(request -> request.header(name)).toList();
    }

    @Override
    public void close() {
        closing.countDown();
        server.stop(0);
        executor.shutdownNow();
    }

    private void serve(HttpExchange exchange) throws IOException {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        exchange.getRequestHeaders().forEach((name, values) -> headers.put(name, String.join(",", values)));
        RecordedRequest request = new RecordedRequest(exchange.getRequestMethod(),
                exchange.getRequestURI().getRawPath(), exchange.getRequestURI().getRawQuery(), headers);
        requests.add(request);

        Function<RecordedRequest, Reply> route = routes.get(request.path());
        Reply reply = route == null ? Reply.status(404) : route.apply(request);
        if (reply.headerDelay != null) {
            pause(reply.headerDelay);
        }

        reply.headers.forEach(exchange.getResponseHeaders()::set);
        byte[] body = reply.body;
        if (request.method().equals("HEAD")) {
            if (!reply.omitContentLength) {
                exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
            }
            exchange.sendResponseHeaders(reply.status, -1);
            exchange.close();
            return;
        }
        // For HttpServer, 0 means chunked and -1 means no body.
        long length = reply.omitContentLength ? 0 : body.length == 0 ? -1 : body.length;
        exchange.sendResponseHeaders(reply.status, length);
        OutputStream out = exchange.getResponseBody();
        int sent = 0;
        if (reply.stallAfter >= 0) {
            sent = Math.min(reply.stallAfter, body.length);
            out.write(body, 0, sent);
            out.flush();
            awaitRelease(reply.release);
        }
        if (reply.truncateAfter >= 0) {
            out.write(body, sent, Math.max(0, Math.min(reply.truncateAfter, body.length) - sent));
            out.flush();
            // Throwing without closing the stream drops the connection, so not even a chunked body ends cleanly.
            throw new IOException("scripted truncation");
        }
        if (reply.gap != null) {
            for (; sent < body.length; sent++) {
                pause(reply.gap);
                out.write(body, sent, 1);
                out.flush();
            }
        }
        try {
            out.write(body, sent, body.length - sent);
        } catch (IOException e) {
            clientGone.countDown();
            throw e;
        }
        exchange.close();
    }

    private void pause(Duration delay) throws IOException {
        try {
            if (closing.await(delay.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new IOException("registry closed");
            }
        } catch (InterruptedException e) {
            throw new IOException("registry closed", e);
        }
    }

    private void awaitRelease(CountDownLatch release) throws IOException {
        do {
            pause(Duration.ofMillis(10));
        } while (release == null || release.getCount() > 0);
    }

    /** One received request; header lookup ignores case. */
    public record RecordedRequest(String method, String path, String query, Map<String, String> headers) {

        public String header(String name) {
            return headers.get(name);
        }
    }

    /** An immutable scripted response; each modifier returns a copy. */
    public static final class Reply {

        private final int status;
        private final Map<String, String> headers;
        private final byte[] body;
        private final Duration headerDelay;
        private final int stallAfter;
        private final CountDownLatch release;
        private final int truncateAfter;
        private final boolean omitContentLength;
        private final Duration gap;

        private Reply(int status, Map<String, String> headers, byte[] body, Duration headerDelay,
                int stallAfter, CountDownLatch release, int truncateAfter, boolean omitContentLength, Duration gap) {
            this.status = status;
            this.headers = headers;
            this.body = body;
            this.headerDelay = headerDelay;
            this.stallAfter = stallAfter;
            this.release = release;
            this.truncateAfter = truncateAfter;
            this.omitContentLength = omitContentLength;
            this.gap = gap;
        }

        public static Reply status(int status) {
            return new Reply(status, Map.of(), new byte[0], null, -1, null, -1, false, null);
        }

        public static Reply ok(byte[] body) {
            return status(200).withBody(body);
        }

        public static Reply ok(String body) {
            return ok(body.getBytes(StandardCharsets.UTF_8));
        }

        public static Reply redirect(String location) {
            return status(307).withHeader("Location", location);
        }

        public static Reply bearerChallenge(String realm, String service, String scope) {
            return status(401).withHeader("WWW-Authenticate",
                    "Bearer realm=\"%s\",service=\"%s\",scope=\"%s\"".formatted(realm, service, scope));
        }

        public Reply withHeader(String name, String value) {
            Map<String, String> copy = new TreeMap<>(headers);
            copy.put(name, value);
            return new Reply(status, copy, body, headerDelay, stallAfter, release, truncateAfter, omitContentLength, gap);
        }

        public Reply withBody(byte[] bytes) {
            return new Reply(status, headers, bytes.clone(), headerDelay, stallAfter, release, truncateAfter,
                    omitContentLength, gap);
        }

        /** Same length, last byte flipped. */
        public Reply corrupted() {
            byte[] wrong = Arrays.copyOf(body, body.length);
            wrong[wrong.length - 1] ^= 1;
            return withBody(wrong);
        }

        public Reply delayHeaders(Duration delay) {
            return new Reply(status, headers, body, delay, stallAfter, release, truncateAfter, omitContentLength, gap);
        }

        /** Sends {@code bytes} of the body, then nothing until the registry closes. Ignored for HEAD. */
        public Reply stallAfter(int bytes) {
            return stallAfter(bytes, null);
        }

        /** Sends {@code bytes} of the body and holds the rest until {@code release} is counted down. */
        public Reply stallAfter(int bytes, CountDownLatch release) {
            return new Reply(status, headers, body, headerDelay, bytes, release, truncateAfter, omitContentLength, gap);
        }

        /** Drops the connection after {@code bytes} of the body. Ignored for HEAD. */
        public Reply truncatedAfter(int bytes) {
            return new Reply(status, headers, body, headerDelay, stallAfter, release, bytes, omitContentLength, gap);
        }

        /** Sends the body one byte at a time, waiting {@code interval} before each. Ignored for HEAD. */
        public Reply trickled(Duration interval) {
            return new Reply(status, headers, body, headerDelay, stallAfter, release, truncateAfter,
                    omitContentLength, interval);
        }

        /** Sends the body chunked. */
        public Reply withoutContentLength() {
            return new Reply(status, headers, body, headerDelay, stallAfter, release, truncateAfter, true, gap);
        }
    }
}
