package org.orchard.woodshed.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.orchard.woodshed.store.Digest;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-process upstream registry on loopback. It serves every repository the same blobs and manifests; with
 * {@link #requireToken} a token is good for the repository it was issued for only.
 */
public final class BenchRegistry implements AutoCloseable {

    /** The name to configure this registry under. */
    public static final String UPSTREAM = "bench";
    public static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";

    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, byte[]> blobs = new ConcurrentHashMap<>();
    /** By tag and by digest. */
    private final Map<String, byte[]> manifests = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();
    private final AtomicInteger failures = new AtomicInteger();
    private volatile boolean requireToken;

    private BenchRegistry() throws IOException {
        // Without this, Nagle and delayed ACKs can add tens of milliseconds to a small response.
        System.setProperty("sun.net.httpserver.nodelay", "true");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 128);
        server.setExecutor(executor);
        server.createContext("/", this::serve);
        server.start();
    }

    public static BenchRegistry start() throws IOException {
        return new BenchRegistry();
    }

    public URI url() {
        InetSocketAddress address = server.getAddress();
        String host = address.getAddress().getHostAddress();
        return URI.create("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + address.getPort());
    }

    /** Registers a blob of {@code size} pseudo-random bytes. */
    public Digest blob(int size) {
        byte[] content = new byte[size];
        new Random(size).nextBytes(content);
        Digest digest = Digest.of(content);
        blobs.put(digest.toString(), content);
        return digest;
    }

    /** Registers a manifest under {@code tag} and under its digest. */
    public Digest manifest(String tag) {
        byte[] body = ("{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_TYPE + "\",\"annotations\":{\"tag\":\""
                + tag + "\"}}").getBytes(StandardCharsets.UTF_8);
        Digest digest = Digest.of(body);
        manifests.put(tag, body);
        manifests.put(digest.toString(), body);
        return digest;
    }

    public void requireToken(boolean required) {
        requireToken = required;
    }

    /** Requests received with {@code method}, token requests and challenged ones included. */
    public int requests(String method) {
        AtomicInteger count = requests.get(method);
        return count == null ? 0 : count.get();
    }

    /** Requests answered with an error other than a token challenge. */
    public int failures() {
        return failures.get();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void serve(HttpExchange exchange) throws IOException {
        requests.computeIfAbsent(exchange.getRequestMethod(), method -> new AtomicInteger()).incrementAndGet();
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/token")) {
            token(exchange);
            return;
        }
        int blob = path.lastIndexOf("/blobs/");
        int manifest = path.lastIndexOf("/manifests/");
        int split = Math.max(blob, manifest);
        if (!path.startsWith("/v2/") || split < 0) {
            fail(exchange, 404);
            return;
        }
        String scope = "repository:" + path.substring("/v2/".length(), split) + ":pull";
        if (requireToken && !("Bearer token-" + scope).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.getResponseHeaders().set("WWW-Authenticate",
                    "Bearer realm=\"" + url() + "/token\",service=\"bench\",scope=\"" + scope + "\"");
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
            return;
        }
        boolean isBlob = blob > manifest;
        String reference = path.substring(split + (isBlob ? "/blobs/" : "/manifests/").length());
        byte[] content = (isBlob ? blobs : manifests).get(reference);
        if (content == null) {
            fail(exchange, 404);
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", isBlob ? "application/octet-stream" : MANIFEST_TYPE);
        exchange.getResponseHeaders().set("Docker-Content-Digest",
                isBlob ? reference : Digest.of(content).toString());
        if (exchange.getRequestMethod().equals("HEAD")) {
            exchange.getResponseHeaders().set("Content-Length", Integer.toString(content.length));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        int first = 0;
        int status = 200;
        String range = exchange.getRequestHeaders().getFirst("Range");
        if (range != null) {
            // Only the open-ended form the benchmarks send.
            first = Integer.parseInt(range.substring("bytes=".length(), range.length() - 1));
            status = 206;
            exchange.getResponseHeaders().set("Content-Range",
                    "bytes " + first + "-" + (content.length - 1) + "/" + content.length);
        }
        exchange.sendResponseHeaders(status, content.length - first);
        exchange.getResponseBody().write(content, first, content.length - first);
        exchange.close();
    }

    private void token(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getQuery();
        String scope = query.substring(query.indexOf("scope=") + "scope=".length());
        byte[] body = ("{\"token\":\"token-" + scope + "\",\"expires_in\":3600}").getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private void fail(HttpExchange exchange, int status) throws IOException {
        failures.incrementAndGet();
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }
}
