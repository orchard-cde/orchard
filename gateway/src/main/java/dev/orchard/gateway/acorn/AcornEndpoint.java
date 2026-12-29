package dev.orchard.gateway.acorn;

import dev.orchard.gateway.api.TrellisApiClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The acorn WebSocket endpoint, served by the TLS listener in
 * {@code AcornListenerConfig} on {@code /acorn/v1/connect} only. The upgrade
 * request carries {@code Authorization: Basic base64(groveId:secret)}; the
 * gateway asks fence to verify the secret and trellis whether the grove may
 * still connect, in that order, and only then upgrades. A fence or trellis
 * that cannot answer is a 503 — never an acceptance. After the upgrade the
 * socket carries one binary message per protocol frame, in both directions.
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

    private final AcornRegistry registry;
    private final FenceAgentVerifyClient fenceVerify;
    private final TrellisApiClient trellis;

    public AcornEndpoint(AcornRegistry registry, FenceAgentVerifyClient fenceVerify, TrellisApiClient trellis) {
        this.registry = registry;
        this.fenceVerify = fenceVerify;
        this.trellis = trellis;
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
        AcornConnection connection = null;
        try (socket) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String head = readHead(in);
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
            out.write(response.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            WsTransport transport = new WsTransport(out);
            AtomicReference<AcornConnection> self = new AtomicReference<>();
            connection = new AcornConnection(groveId, transport,
                    () -> registry.register(self.get()),
                    () -> registry.unregister(groveId, self.get()));
            self.set(connection);
            connection.start();
            readLoop(in, transport, connection);
        } catch (IOException e) {
            log.debug("acorn socket ended: {}", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("acorn endpoint failed", e);
        } finally {
            if (connection != null) {
                connection.close();
            }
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
        boolean masked = (second & 0x80) != 0;
        long length = second & 0x7f;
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
        byte[] mask = masked ? in.readNBytes(4) : null;
        if (masked && mask.length != 4) {
            throw new IOException("truncated websocket mask");
        }
        byte[] payload = in.readNBytes((int) length);
        if (payload.length != length) {
            throw new IOException("truncated websocket frame payload");
        }
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i % 4];
            }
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

        WsTransport(OutputStream out) {
            this.out = out;
        }

        @Override
        public synchronized void send(byte[] frameBytes) throws IOException {
            writeFrame(0x2, frameBytes, 0, frameBytes.length);
        }

        synchronized void sendControl(int opcode, byte[] payload) throws IOException {
            writeFrame(opcode, payload, 0, payload.length);
        }

        private void writeFrame(int opcode, byte[] payload, int offset, int length) throws IOException {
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
            out.write(header.toByteArray());
            out.write(payload, offset, length);
            out.flush();
        }

        @Override
        public synchronized void close() {
            try {
                out.write(new byte[]{(byte) 0x88, 0x00});
                out.flush();
            } catch (IOException ignored) {
                // The peer is already gone.
            }
            try {
                out.close();
            } catch (IOException ignored) {
                // The peer is already gone.
            }
        }
    }
}
