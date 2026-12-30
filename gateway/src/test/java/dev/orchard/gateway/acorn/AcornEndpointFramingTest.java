package dev.orchard.gateway.acorn;

import dev.orchard.gateway.acorn.protocol.Frame;
import dev.orchard.gateway.acorn.protocol.FrameType;
import dev.orchard.gateway.acorn.protocol.Messages;
import dev.orchard.gateway.api.TrellisApiClient;
import dev.orchard.gateway.config.GatewayProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The endpoint's HTTP head, WebSocket framing and socket limits, driven by a hand-written
 * client over a plain socket (TLS is {@link AcornEndpointSocketTest}'s business).
 */
class AcornEndpointFramingTest {

    private static final Duration LONG = Duration.ofSeconds(60);

    private final UUID groveId = UUID.randomUUID();
    private final List<AutoCloseable> closeables = new ArrayList<>();
    private AcornRegistry registry;
    private ServerSocket server;

    private void serve(AcornEndpoint.Limits limits) throws IOException {
        serve((fence, trellis) -> new AcornEndpoint(registry, fence, trellis, limits));
    }

    private void serve(BiFunction<FenceAgentVerifyClient, TrellisApiClient, AcornEndpoint> create)
            throws IOException {
        FenceAgentVerifyClient fence = mock(FenceAgentVerifyClient.class);
        TrellisApiClient trellis = mock(TrellisApiClient.class);
        when(fence.verify(eq(groveId), any())).thenReturn(true);
        when(trellis.agentStatus(groveId)).thenReturn(TrellisApiClient.AgentStatus.ALLOWED);
        registry = new AcornRegistry(trellis, Clock.systemUTC(), LONG);
        AcornEndpoint endpoint = create.apply(fence, trellis);
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        closeables.add(server);
        ServerSocket accepting = server;
        Thread.ofVirtual().start(() -> {
            while (!accepting.isClosed()) {
                try {
                    Socket socket = accepting.accept();
                    Thread.ofVirtual().start(() -> endpoint.handle(socket));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    private void serve() throws IOException {
        serve(new AcornEndpoint.Limits(LONG, 16, LONG, LONG));
    }

    @AfterEach
    void stop() throws Exception {
        for (AutoCloseable closeable : closeables) {
            closeable.close();
        }
    }

    private record Ws(int opcode, byte[] payload) {}

    private Socket connect() throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
        socket.setSoTimeout(10_000);
        closeables.add(socket);
        return socket;
    }

    private String upgradeRequest() {
        return "GET /acorn/v1/connect HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Authorization: Basic " + Base64.getEncoder().encodeToString((groveId + ":s").getBytes()) + "\r\n\r\n";
    }

    private Socket upgrade() throws IOException {
        Socket socket = connect();
        socket.getOutputStream().write(upgradeRequest().getBytes(StandardCharsets.US_ASCII));
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int b = socket.getInputStream().read();
            if (b < 0) {
                throw new EOFException("no upgrade: " + head);
            }
            head.append((char) b);
        }
        assertThat(head.toString()).startsWith("HTTP/1.1 101");
        return socket;
    }

    /** One client frame; {@code first} carries FIN, RSV and the opcode. */
    private static void write(Socket socket, int first, byte[] payload, boolean masked) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(first);
        int mask = masked ? 0x80 : 0;
        if (payload.length < 126) {
            out.write(mask | payload.length);
        } else {
            out.write(mask | 126);
            out.write(payload.length >>> 8);
            out.write(payload.length);
        }
        byte[] key = {1, 2, 3, 4};
        if (masked) {
            out.writeBytes(key);
        }
        for (int i = 0; i < payload.length; i++) {
            out.write(masked ? payload[i] ^ key[i % 4] : payload[i]);
        }
        socket.getOutputStream().write(out.toByteArray());
    }

    private static Ws read(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        int first = in.readUnsignedByte();
        int length = in.readUnsignedByte();
        if (length == 126) {
            length = in.readUnsignedShort();
        }
        byte[] payload = new byte[length];
        in.readFully(payload);
        return new Ws(first & 0x0f, payload);
    }

    /** True once the server has hung up: end of stream or reset, never a read timeout. */
    private static boolean hangsUp(Socket socket) throws IOException {
        try {
            while (socket.getInputStream().read() >= 0) {
                // drain
            }
            return true;
        } catch (SocketException e) {
            return true;
        }
    }

    private static byte[] helloOk() {
        return new Frame(FrameType.HELLO_OK, 0, new Messages.HelloOk(1, "raw", "linux", "amd64", 0).encode()).encoded();
    }

    private boolean connected() throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (registry.connection(groveId).isEmpty() && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        return registry.connection(groveId).isPresent();
    }

    @Test
    void fragmentedMessagesAndPingsBetweenThemWork() throws Exception {
        serve();
        Socket socket = upgrade();
        assertThat(read(socket).opcode()).isEqualTo(2); // HELLO
        byte[] frame = helloOk();

        write(socket, 0x02, java.util.Arrays.copyOfRange(frame, 0, 10), true);
        write(socket, 0x89, "hi".getBytes(), true);
        write(socket, 0x80, java.util.Arrays.copyOfRange(frame, 10, frame.length), true);

        Ws pong = read(socket);
        assertThat(pong.opcode()).isEqualTo(0xA);
        assertThat(pong.payload()).isEqualTo("hi".getBytes());
        assertThat(connected()).isTrue();
    }

    @Test
    void theConfiguredControlQueueLimitReachesEachConnection() throws Exception {
        GatewayProperties properties = new GatewayProperties();
        properties.setAcornMaxQueuedControlBytes(123_456);
        serve((fence, trellis) -> new AcornEndpoint(registry, fence, trellis, properties));
        Socket socket = upgrade();
        read(socket); // HELLO
        write(socket, 0x82, helloOk(), true);
        assertThat(connected()).isTrue();

        assertThat(registry.connection(groveId).orElseThrow().maxQueuedControlBytes()).isEqualTo(123_456);
    }

    enum Violation {
        UNMASKED(0x82, 4, false),
        RSV_BIT(0xC2, 4, true),
        FRAGMENTED_PING(0x09, 4, true),
        LONG_PING(0x89, 126, true),
        TEXT_MESSAGE(0x81, 4, true);

        private final int first;
        private final int length;
        private final boolean masked;

        Violation(int first, int length, boolean masked) {
            this.first = first;
            this.length = length;
            this.masked = masked;
        }
    }

    @ParameterizedTest
    @EnumSource(Violation.class)
    void framingViolationsEndTheConnection(Violation violation) throws Exception {
        serve();
        Socket socket = upgrade();

        write(socket, violation.first, new byte[violation.length], violation.masked);

        assertThat(hangsUp(socket)).isTrue();
    }

    @Test
    void anOversizedFrameEndsTheConnection() throws Exception {
        serve();
        Socket socket = upgrade();

        socket.getOutputStream().write(new byte[]{(byte) 0x82, (byte) 0xff, 0, 0, 0, 0, 1, 0, 0, 0});

        assertThat(hangsUp(socket)).isTrue();
    }

    @Test
    void anOversizedHeadIsDropped() throws Exception {
        serve();
        Socket socket = connect();
        try {
            socket.getOutputStream().write(("GET / HTTP/1.1\r\nX: " + "a".repeat(70_000)).getBytes());
        } catch (IOException reset) {
            // The server may hang up before all of it is written.
        }

        assertThat(hangsUp(socket)).isTrue();
    }

    @Test
    void aHeadThatNeverFinishesIsCutOff_howeverItTrickles() throws Exception {
        serve(new AcornEndpoint.Limits(Duration.ofMillis(300), 16, LONG, LONG));
        Socket socket = connect();
        Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    socket.getOutputStream().write('G');
                    Thread.sleep(50);
                }
            } catch (IOException | InterruptedException done) {
                // cut off
            }
        });

        assertThat(hangsUp(socket)).isTrue();
    }

    @Test
    void unauthenticatedConnectionsAreCapped_andUpgradedOnesDoNotCount() throws Exception {
        serve(new AcornEndpoint.Limits(LONG, 1, LONG, LONG));
        upgrade();
        Socket idle = connect(); // the one permit
        Thread.sleep(200);

        assertThat(hangsUp(connect())).isTrue();
        idle.close();
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aConnectionWithoutHelloOkIsDropped_evenWhilePonging() throws Exception {
        serve(new AcornEndpoint.Limits(LONG, 16, LONG, LONG, Duration.ofMillis(300), 16, 16));
        Socket socket = upgrade();
        read(socket); // HELLO
        Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    write(socket, 0x8A, new byte[0], true);
                    Thread.sleep(50);
                }
            } catch (IOException | InterruptedException done) {
                // cut off
            }
        });

        assertThat(hangsUp(socket)).isTrue();
        assertThat(registry.connection(groveId)).isEmpty();
    }

    @Test
    void helloOkInTimeKeepsTheConnection() throws Exception {
        serve(new AcornEndpoint.Limits(LONG, 16, LONG, LONG, Duration.ofMillis(300), 16, 16));
        Socket socket = upgrade();
        read(socket);
        write(socket, 0x82, helloOk(), true);
        assertThat(connected()).isTrue();

        Thread.sleep(800);

        assertThat(registry.connection(groveId)).isPresent();
    }

    @Test
    void unauthenticatedConnectionsAreCappedPerSource() throws Exception {
        serve(new AcornEndpoint.Limits(LONG, 16, LONG, LONG, LONG, 1, 16));
        Socket idle = connect(); // the source's one permit
        Thread.sleep(200);

        assertThat(hangsUp(connect())).isTrue();
        idle.close();
        Thread.sleep(200);
        upgrade(); // and it comes back
    }

    @Test
    void connectionsPerGroveAreCapped_andFreedOnClose() throws Exception {
        serve(new AcornEndpoint.Limits(LONG, 16, LONG, LONG, LONG, 16, 2));
        Socket first = upgrade();
        upgrade();

        Socket third = connect();
        third.getOutputStream().write(upgradeRequest().getBytes(StandardCharsets.US_ASCII));
        assertThat(new String(third.getInputStream().readNBytes(12), StandardCharsets.US_ASCII))
                .isEqualTo("HTTP/1.1 429");

        first.close();
        Thread.sleep(200);
        upgrade();
    }

    @Test
    void theDefaultLimitsBoundEveryResource() {
        assertThat(AcornEndpoint.Limits.DEFAULT).satisfies(limits -> {
            assertThat(limits.helloTimeout()).isEqualTo(Duration.ofSeconds(10));
            assertThat(limits.maxUnauthenticated()).isEqualTo(64);
            assertThat(limits.maxUnauthenticatedPerSource()).isEqualTo(16);
            assertThat(limits.maxPerGrove()).isEqualTo(4);
        });
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anIdleLinkIsPinged_andDroppedWhenNothingComesBack() throws Exception {
        serve(new AcornEndpoint.Limits(LONG, 16, Duration.ofMillis(100), Duration.ofMillis(500)));
        Socket socket = upgrade();
        read(socket); // HELLO
        write(socket, 0x82, helloOk(), true);
        assertThat(connected()).isTrue();

        assertThat(read(socket).opcode()).isEqualTo(9);
        assertThat(hangsUp(socket)).isTrue();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (registry.connection(groveId).isPresent() && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertThat(registry.connection(groveId)).isEmpty();
    }

    @Test
    void aPeerThatStopsReadingIsDropped_andNoSenderWaitsForIt() throws Exception {
        serve();
        Socket socket = upgrade();
        read(socket);
        write(socket, 0x82, helloOk(), true);
        assertThat(connected()).isTrue();
        AcornConnection connection = registry.connection(groveId).orElseThrow();
        var opening = connection.openStream(new Messages.OpenExec("cat", Map.of(), ""));
        // The peer never reads again: the socket fills, then the queue behind it.
        Thread sender = Thread.ofVirtual().start(() -> {
            for (int i = 0; i < 2000; i++) {
                connection.openStream(new Messages.OpenExec("x".repeat(60_000), Map.of(), ""));
            }
        });

        assertThat(sender.join(Duration.ofSeconds(10))).isTrue();
        // The socket is closed under the stuck write, so the writer finishes too.
        assertThat(Thread.ofVirtual().start(connection::flush).join(Duration.ofSeconds(10))).isTrue();
        assertThat(connection.isClosed()).isTrue();
        assertThat(opening).isDone();
    }
}
