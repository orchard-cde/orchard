package dev.orchard.gateway.acorn;

import dev.orchard.gateway.api.TrellisApiClient;
import dev.orchard.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The acorn WebSocket endpoint, served by the TLS listener in
 * {@code AcornListenerConfig} on {@code /acorn/v1/connect} only. The upgrade
 * request carries {@code Authorization: Basic base64(groveId:secret)}; the
 * gateway asks fence to verify the secret and trellis whether the grove may
 * still connect, in that order, and only then upgrades. A fence or trellis
 * that cannot answer is a 503 — never an acceptance. After the upgrade the
 * socket carries one binary message per protocol frame, in both directions.
 *
 * <p>The listener is reachable by anyone, so a socket that has not authenticated
 * gets a deadline for its TLS handshake and request head and counts against a
 * cap, overall and per source address. An upgraded one must send {@code HELLO_OK}
 * in time, counts against its grove's cap, is pinged, and is dropped when it goes
 * silent or stops taking writes.
 *
 * <p>The HTTP layer is hand-rolled over the TLS socket: the JDK's
 * {@code com.sun.net.httpserver} closes the exchange streams on a 101
 * response, which is exactly the upgrade this endpoint lives on.
 */
@Component
public final class AcornEndpoint {

    private static final Logger log = LoggerFactory.getLogger(AcornEndpoint.class);
    static final String CONNECT_PATH = "/acorn/v1/connect";
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_MESSAGE_BYTES = 4 << 20;
    private static final int MAX_HEAD_BYTES = 64 << 10;

    /** Authorization failed with the HTTP status to answer the upgrade with. */
    static final class AccessDenied extends RuntimeException {
        private final int status;

        AccessDenied(int status, String message) {
            super(message);
            this.status = status;
        }

        int status() {
            return status;
        }
    }

    /** How long after the upgrade a daemon has to send {@code HELLO_OK}. */
    static final Duration HELLO_TIMEOUT = Duration.ofSeconds(10);
    /** Connections short of authentication, from all sources together. */
    static final int MAX_UNAUTHENTICATED = 64;
    /**
     * The same from one source address. Well above what one daemon needs, since every grove
     * behind one NAT (a rootless engine, a proxy) shares an address.
     */
    static final int MAX_UNAUTHENTICATED_PER_SOURCE = 16;
    /**
     * Upgraded connections one grove may hold: the live one, its replacement, and two dead
     * links not yet dropped by the idle timeout.
     */
    static final int MAX_CONNECTIONS_PER_GROVE = 4;

    /**
     * Socket limits: how long the handshake and request head may take, how many connections
     * may be short of authentication at once (in all and per source), how often an upgraded
     * link is pinged, how long it may send nothing (or take nothing) before it is dropped,
     * how long it has to send {@code HELLO_OK}, how many one grove may hold, and how many bytes
     * of control frames may wait to be written on each.
     */
    record Limits(Duration headTimeout, int maxUnauthenticated, Duration pingInterval, Duration idleTimeout,
                  Duration helloTimeout, int maxUnauthenticatedPerSource, int maxPerGrove,
                  int maxQueuedControlBytes) {
        static final Limits DEFAULT =
                new Limits(Duration.ofSeconds(10), MAX_UNAUTHENTICATED, Duration.ofSeconds(20), Duration.ofSeconds(60));

        /** With the default limit on queued control frames. */
        Limits(Duration headTimeout, int maxUnauthenticated, Duration pingInterval, Duration idleTimeout,
               Duration helloTimeout, int maxUnauthenticatedPerSource, int maxPerGrove) {
            this(headTimeout, maxUnauthenticated, pingInterval, idleTimeout, helloTimeout,
                    maxUnauthenticatedPerSource, maxPerGrove, AcornConnection.MAX_QUEUED_CONTROL_BYTES);
        }

        Limits withMaxQueuedControlBytes(int bytes) {
            return new Limits(headTimeout, maxUnauthenticated, pingInterval, idleTimeout, helloTimeout,
                    maxUnauthenticatedPerSource, maxPerGrove, bytes);
        }

        /** With the fixed handshake deadline and per-source and per-grove caps. */
        Limits(Duration headTimeout, int maxUnauthenticated, Duration pingInterval, Duration idleTimeout) {
            this(headTimeout, maxUnauthenticated, pingInterval, idleTimeout,
                    HELLO_TIMEOUT, MAX_UNAUTHENTICATED_PER_SOURCE, MAX_CONNECTIONS_PER_GROVE);
        }
    }

    private final AcornRegistry registry;
    private final FenceAgentVerifyClient fenceVerify;
    private final TrellisApiClient trellis;
    private final Limits limits;
    private final Semaphore unauthenticated;
    private final Map<String, Integer> unauthenticatedBySource = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> connectionsByGrove = new ConcurrentHashMap<>();

    @Autowired
    public AcornEndpoint(AcornRegistry registry, FenceAgentVerifyClient fenceVerify, TrellisApiClient trellis,
                         GatewayProperties properties) {
        this(registry, fenceVerify, trellis,
                Limits.DEFAULT.withMaxQueuedControlBytes(properties.getAcornMaxQueuedControlBytes()));
    }

    /** With the default limits. */
    AcornEndpoint(AcornRegistry registry, FenceAgentVerifyClient fenceVerify, TrellisApiClient trellis) {
        this(registry, fenceVerify, trellis, Limits.DEFAULT);
    }

    AcornEndpoint(AcornRegistry registry, FenceAgentVerifyClient fenceVerify, TrellisApiClient trellis,
                  Limits limits) {
        this.registry = registry;
        this.fenceVerify = fenceVerify;
        this.trellis = trellis;
        this.limits = limits;
        this.unauthenticated = new Semaphore(limits.maxUnauthenticated());
    }

    /**
     * Parses the {@code Basic} credentials and checks them: fence must verify
     * the secret and trellis must still allow this grove's agent. Returns the
     * grove id on success; throws {@link AccessDenied} with 401 (bad or
     * malformed credentials), 403 (grove clearing/cleared/orphaned), 404
     * (unknown grove) or 503 (fence/trellis could not answer).
     */
    UUID authorize(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.regionMatches(true, 0, "Basic ", 0, 6)) {
            throw new AccessDenied(401, "missing Basic authorization");
        }
        String decoded;
        try {
            decoded = new String(Base64.getDecoder().decode(authorizationHeader.substring(6).trim()),
                    StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new AccessDenied(401, "malformed Basic authorization");
        }
        int colon = decoded.indexOf(':');
        if (colon <= 0 || colon == decoded.length() - 1) {
            throw new AccessDenied(401, "Basic authorization is not groveId:secret");
        }
        UUID groveId;
        try {
            groveId = UUID.fromString(decoded.substring(0, colon));
        } catch (IllegalArgumentException e) {
            throw new AccessDenied(401, "acorn grove id is not a UUID");
        }
        String secret = decoded.substring(colon + 1);

        boolean verified;
        try {
            verified = fenceVerify.verify(groveId, secret);
        } catch (FenceAgentVerifyClient.GatewayTokenRejected e) {
            log.error("acorn verify for grove {} failed: {}; no grove can connect until the gateway's "
                    + "fence credentials are accepted", groveId, e.getMessage());
            throw new AccessDenied(503, "fence cannot verify acorn secrets right now");
        } catch (RuntimeException e) {
            log.warn("acorn verify for grove {} could not reach fence: {}", groveId, e.getMessage());
            throw new AccessDenied(503, "fence cannot verify acorn secrets right now");
        }
        if (!verified) {
            throw new AccessDenied(401, "acorn secret rejected");
        }

        TrellisApiClient.AgentStatus status;
        try {
            status = trellis.agentStatus(groveId);
        } catch (RuntimeException e) {
            log.warn("acorn agent check for grove {} could not reach trellis: {}", groveId, e.getMessage());
            throw new AccessDenied(503, "trellis cannot say whether this grove may connect right now");
        }
        return switch (status) {
            case ALLOWED -> groveId;
            case CLEARED -> throw new AccessDenied(403, "grove is being cleared");
            case UNKNOWN -> throw new AccessDenied(404, "unknown grove");
        };
    }

    /** Handles one connected socket for its lifetime: HTTP head, upgrade, then frames until the peer goes away. */
    public void handle(Socket socket) {
        handle(socket, socket);
    }

    /**
     * As {@link #handle(Socket)}. {@code abort} is what to close to drop the link from another
     * thread: under TLS, the raw socket, whose close waits for no read or write in progress.
     */
    void handle(Socket socket, Closeable abort) {
        String source = String.valueOf(socket.getInetAddress());
        if (!acquire(unauthenticatedBySource, source, limits.maxUnauthenticatedPerSource())) {
            log.debug("acorn connection refused: too many unauthenticated connections from {}", source);
            closeQuietly(abort);
            return;
        }
        if (!unauthenticated.tryAcquire()) {
            release(unauthenticatedBySource, source);
            log.debug("acorn connection refused: too many unauthenticated connections");
            closeQuietly(abort);
            return;
        }
        AtomicBoolean pending = new AtomicBoolean(true);
        AcornConnection connection = null;
        Thread keepAlive = null;
        UUID heldGrove = null;
        CompletableFuture<Void> handshaken = new CompletableFuture<>();
        // An absolute deadline: a read timeout alone lets a trickle of bytes hold the socket.
        CompletableFuture<Void> headRead = new CompletableFuture<>();
        headRead.orTimeout(limits.headTimeout().toMillis(), TimeUnit.MILLISECONDS).whenComplete((done, late) -> {
            if (late != null) {
                closeQuietly(abort);
            }
        });
        try (socket) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String head = readHead(in);
            headRead.complete(null);
            if (head == null) {
                return;
            }
            List<String> lines = head.lines().toList();
            String[] requestLine = lines.get(0).split(" ");
            if (requestLine.length < 2) {
                writeStatus(out, 400);
                return;
            }
            Map<String, String> headers = parseHeaders(lines);
            String path = requestLine[1].split("\\?", 2)[0];
            if (!CONNECT_PATH.equals(path)) {
                writeStatus(out, 404);
                return;
            }
            if (!"GET".equals(requestLine[0])) {
                writeStatus(out, 405);
                return;
            }
            UUID groveId;
            try {
                groveId = authorize(headers.get("authorization"));
            } catch (AccessDenied denied) {
                log.debug("acorn upgrade refused ({}): {}", denied.status(), denied.getMessage());
                writeStatus(out, denied.status());
                return;
            }
            if (!isWebSocketUpgrade(headers)) {
                writeStatus(out, 400);
                return;
            }

            String accept = webSocketAccept(headers.get("sec-websocket-key"));
            String response = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n"
                    + "\r\n";
            if (!acquire(connectionsByGrove, groveId, limits.maxPerGrove())) {
                log.warn("acorn grove {} already holds {} connections; refusing another",
                        groveId, limits.maxPerGrove());
                writeStatus(out, 429);
                return;
            }
            heldGrove = groveId;
            socket.setSoTimeout((int) limits.idleTimeout().toMillis());
            pending.set(false);
            unauthenticated.release();
            release(unauthenticatedBySource, source);
            out.write(response.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            WsTransport transport = new WsTransport(out, abort);
            AtomicReference<AcornConnection> self = new AtomicReference<>();
            connection = new AcornConnection(groveId, transport,
                    () -> {
                        handshaken.complete(null);
                        registry.register(self.get());
                    },
                    () -> registry.unregister(groveId, self.get()),
                    limits.maxQueuedControlBytes());
            self.set(connection);
            keepAlive = Thread.ofVirtual().name("acorn-ping").start(() -> keepAlive(transport, abort));
            connection.start();
            // Pongs keep the link from going idle, so the handshake has its own deadline.
            handshaken.orTimeout(limits.helloTimeout().toMillis(), TimeUnit.MILLISECONDS).whenComplete((done, late) -> {
                if (late != null) {
                    log.debug("acorn grove {} sent no HELLO_OK in time; dropping it", groveId);
                    closeQuietly(abort);
                }
            });
            readLoop(in, transport, connection);
        } catch (IOException e) {
            log.debug("acorn socket ended: {}", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("acorn endpoint failed", e);
        } finally {
            headRead.complete(null);
            handshaken.complete(null);
            if (pending.get()) {
                unauthenticated.release();
                release(unauthenticatedBySource, source);
            }
            if (heldGrove != null) {
                release(connectionsByGrove, heldGrove);
            }
            if (keepAlive != null) {
                keepAlive.interrupt();
            }
            if (connection != null) {
                connection.close();
            }
        }
    }

    /** Takes one of {@code key}'s slots; false when all {@code max} are held. */
    private static <K> boolean acquire(Map<K, Integer> held, K key, int max) {
        AtomicBoolean taken = new AtomicBoolean();
        held.compute(key, (k, count) -> {
            int now = count == null ? 0 : count;
            if (now >= max) {
                return count;
            }
            taken.set(true);
            return now + 1;
        });
        return taken.get();
    }

    private static <K> void release(Map<K, Integer> held, K key) {
        held.computeIfPresent(key, (k, count) -> count > 1 ? count - 1 : null);
    }

    /**
     * Pings until interrupted. Silence is caught by the socket's read timeout; a peer that
     * stops taking writes is caught here, since it can leave every writer, the reader
     * included, blocked.
     */
    private void keepAlive(WsTransport transport, Closeable abort) {
        try {
            while (true) {
                Thread.sleep(limits.pingInterval());
                if (transport.stalledFor().compareTo(limits.idleTimeout()) > 0) {
                    log.debug("acorn link stopped taking writes; dropping it");
                    closeQuietly(abort);
                    return;
                }
                // On its own thread: a ping that blocks must not stop this watch.
                Thread.ofVirtual().start(() -> {
                    try {
                        transport.sendControl(0x9, new byte[0]);
                    } catch (IOException e) {
                        closeQuietly(abort);
                    }
                });
            }
        } catch (InterruptedException done) {
            // The connection has ended.
        }
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Already gone.
        }
    }

    /** Reads the HTTP head up to the blank line; null when the peer sent nothing at all. */
    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        byte[] endMarker = {'\r', '\n', '\r', '\n'};
        int value;
        while ((value = in.read()) >= 0) {
            head.write(value);
            if (head.size() > MAX_HEAD_BYTES) {
                throw new IOException("HTTP head too large");
            }
            matched = value == endMarker[matched] ? matched + 1 : (value == '\r' ? 1 : 0);
            if (matched == endMarker.length) {
                return head.toString(StandardCharsets.ISO_8859_1);
            }
        }
        return head.size() == 0 ? null : head.toString(StandardCharsets.ISO_8859_1);
    }

    private static Map<String, String> parseHeaders(List<String> lines) {
        Map<String, String> headers = new HashMap<>();
        for (String line : lines.subList(1, lines.size())) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            headers.merge(name, value, (a, b) -> a + "," + b);
        }
        return headers;
    }

    private void readLoop(InputStream in, WsTransport transport, AcornConnection connection) throws IOException {
        ByteArrayOutputStream fragments = new ByteArrayOutputStream();
        boolean fragmenting = false;
        int fragmentOpcode = -1;
        WsFrame frame;
        while ((frame = readWsFrame(in)) != null) {
            switch (frame.opcode()) {
                case 0x8 -> {
                    return;
                }
                case 0x9 -> transport.sendControl(0xA, frame.payload());
                case 0xA -> {
                    // Pong to our ping, if any; nothing to do.
                }
                case 0x1, 0x2 -> {
                    if (fragmenting) {
                        throw new IOException("new data frame during a fragmented message");
                    }
                    if (frame.fin()) {
                        deliver(frame.opcode(), frame.payload(), connection);
                    } else {
                        fragmenting = true;
                        fragmentOpcode = frame.opcode();
                        fragments.writeBytes(frame.payload());
                        checkSize(fragments);
                    }
                }
                case 0x0 -> {
                    if (!fragmenting) {
                        throw new IOException("continuation frame without a start frame");
                    }
                    fragments.writeBytes(frame.payload());
                    checkSize(fragments);
                    if (frame.fin()) {
                        deliver(fragmentOpcode, fragments.toByteArray(), connection);
                        fragments.reset();
                        fragmenting = false;
                        fragmentOpcode = -1;
                    }
                }
                default -> throw new IOException("unknown websocket opcode " + frame.opcode());
            }
        }
        connection.onTransportClosed();
    }

    private void deliver(int opcode, byte[] payload, AcornConnection connection) throws IOException {
        if (opcode != 0x2) {
            throw new IOException("expected binary websocket messages, got opcode " + opcode);
        }
        connection.onBytes(payload);
    }

    private static void checkSize(ByteArrayOutputStream fragments) throws IOException {
        if (fragments.size() > MAX_MESSAGE_BYTES) {
            throw new IOException("websocket message too large");
        }
    }

    private record WsFrame(boolean fin, int opcode, byte[] payload) {}

    private static WsFrame readWsFrame(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        int second = in.read();
        if (second < 0) {
            throw new IOException("truncated websocket frame");
        }
        boolean fin = (first & 0x80) != 0;
        int opcode = first & 0x0f;
        long length = second & 0x7f;
        // RFC 6455 §5: client frames are masked, no extension was agreed, and control
        // frames are whole and short.
        if ((first & 0x70) != 0) {
            throw new IOException("websocket reserved bits set");
        }
        if ((second & 0x80) == 0) {
            throw new IOException("unmasked websocket frame");
        }
        if (opcode >= 0x8 && (!fin || length > 125)) {
            throw new IOException("fragmented or oversized websocket control frame");
        }
        if (length == 126) {
            length = (readByte(in) << 8) | readByte(in);
        } else if (length == 127) {
            length = 0;
            for (int i = 0; i < 8; i++) {
                length = (length << 8) | readByte(in);
            }
        }
        if (length < 0 || length > MAX_MESSAGE_BYTES) {
            throw new IOException("websocket frame too large: " + length);
        }
        byte[] mask = in.readNBytes(4);
        if (mask.length != 4) {
            throw new IOException("truncated websocket mask");
        }
        byte[] payload = in.readNBytes((int) length);
        if (payload.length != length) {
            throw new IOException("truncated websocket frame payload");
        }
        for (int i = 0; i < payload.length; i++) {
            payload[i] ^= mask[i % 4];
        }
        return new WsFrame(fin, opcode, payload);
    }

    private static int readByte(InputStream in) throws IOException {
        int value = in.read();
        if (value < 0) {
            throw new IOException("truncated websocket frame");
        }
        return value;
    }

    private static boolean isWebSocketUpgrade(Map<String, String> headers) {
        String upgrade = headers.get("upgrade");
        String connection = headers.get("connection");
        String key = headers.get("sec-websocket-key");
        String version = headers.get("sec-websocket-version");
        return upgrade != null && upgrade.equalsIgnoreCase("websocket")
                && connection != null && List.of(connection.toLowerCase().split(","))
                        .stream().map(String::trim).anyMatch("upgrade"::equals)
                && key != null && !key.isBlank()
                && "13".equals(version);
    }

    private static String webSocketAccept(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest((key.trim() + WS_GUID).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    private static void writeStatus(OutputStream out, int status) throws IOException {
        String reason = switch (status) {
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 429 -> "Too Many Requests";
            case 503 -> "Service Unavailable";
            default -> "Error";
        };
        String response = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Length: 0\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        out.write(response.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** Server-side WebSocket writer: unmasked frames, one lock for data and control. */
    static final class WsTransport implements AcornConnection.Transport {
        private final OutputStream out;
        private final Closeable abort;
        private final ReentrantLock lock = new ReentrantLock();
        /** {@code System.nanoTime()} when the write in progress began, or 0. */
        private volatile long writingSince;

        WsTransport(OutputStream out, Closeable abort) {
            this.out = out;
            this.abort = abort;
        }

        @Override
        public void send(byte[] frameBytes) throws IOException {
            lock.lock();
            try {
                writeFrame(0x2, frameBytes);
            } finally {
                lock.unlock();
            }
        }

        void sendControl(int opcode, byte[] payload) throws IOException {
            lock.lock();
            try {
                writeFrame(opcode, payload);
            } finally {
                lock.unlock();
            }
        }

        Duration stalledFor() {
            long since = writingSince;
            return since == 0 ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - since);
        }

        private void writeFrame(int opcode, byte[] payload) throws IOException {
            int length = payload.length;
            ByteArrayOutputStream header = new ByteArrayOutputStream(10);
            header.write(0x80 | opcode);
            if (length < 126) {
                header.write(length);
            } else if (length <= 0xffff) {
                header.write(126);
                header.write((length >>> 8) & 0xff);
                header.write(length & 0xff);
            } else {
                header.write(127);
                long wide = length;
                for (int shift = 56; shift >= 0; shift -= 8) {
                    header.write((int) (wide >>> shift) & 0xff);
                }
            }
            writingSince = System.nanoTime();
            try {
                out.write(header.toByteArray());
                out.write(payload);
                out.flush();
            } finally {
                writingSince = 0;
            }
        }

        /** Says goodbye if the writer is free, then drops the socket. Never waits for a stuck send. */
        @Override
        public void close() {
            if (lock.tryLock()) {
                // The goodbye itself may block on a full socket: the deadline drops it.
                CompletableFuture<Void> said = new CompletableFuture<>();
                said.orTimeout(1, TimeUnit.SECONDS).whenComplete((done, late) -> {
                    if (late != null) {
                        closeQuietly(abort);
                    }
                });
                try {
                    out.write(new byte[]{(byte) 0x88, 0x00});
                    out.flush();
                } catch (IOException ignored) {
                    // The peer is already gone.
                } finally {
                    said.complete(null);
                    lock.unlock();
                }
            }
            closeQuietly(abort);
        }
    }
}
