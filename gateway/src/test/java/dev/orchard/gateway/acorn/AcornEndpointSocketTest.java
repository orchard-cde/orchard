package dev.orchard.gateway.acorn;

import dev.orchard.gateway.acorn.protocol.Frame;
import dev.orchard.gateway.acorn.protocol.FrameType;
import dev.orchard.gateway.acorn.protocol.Messages;
import dev.orchard.gateway.api.TrellisApiClient;
import dev.orchard.gateway.config.GatewayProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The real thing: a TLS WebSocket from a stand-in daemon to the endpoint,
 * frames in both directions, sharing one connection for two streams.
 */
class AcornEndpointSocketTest {

    private final UUID groveId = UUID.randomUUID();
    private final String secret = "test-secret-for-the-socket-test";

    private AcornListenerConfig.AcornServerHandle server;
    private AcornRegistry registry;
    private HttpClient client;
    private FenceAgentVerifyClient fenceVerify;
    private TrellisApiClient trellis;

    /** A minimal acorn daemon: answers HELLO, records every frame it receives. */
    static final class FakeDaemon implements WebSocket.Listener {
        final List<Frame> received = new CopyOnWriteArrayList<>();
        private final ByteArrayOutputStream assembly = new ByteArrayOutputStream();
        volatile WebSocket socket;

        @Override
        public void onOpen(WebSocket webSocket) {
            socket = webSocket;
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            synchronized (assembly) {
                assembly.writeBytes(bytes);
                if (last) {
                    byte[] all = assembly.toByteArray();
                    assembly.reset();
                    int pos = 0;
                    while (pos < all.length) {
                        int payloadLen = ((all[pos + 12] & 0xff) << 24) | ((all[pos + 13] & 0xff) << 16)
                                | ((all[pos + 14] & 0xff) << 8) | (all[pos + 15] & 0xff);
                        Frame frame = Frame.decode(Arrays.copyOfRange(all, pos, pos + 16 + payloadLen));
                        received.add(frame);
                        pos += 16 + payloadLen;
                        if (frame.type() == FrameType.HELLO) {
                            send(new Frame(FrameType.HELLO_OK, 0,
                                    new Messages.HelloOk(1, "fake-daemon", "linux", "amd64", 0).encode()));
                        }
                    }
                }
            }
            webSocket.request(1);
            return null;
        }

        void send(Frame frame) {
            socket.sendBinary(ByteBuffer.wrap(frame.encoded()), true).join();
        }

        Frame await(Predicate<Frame> wanted) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                for (Frame frame : received) {
                    if (wanted.test(frame)) {
                        return frame;
                    }
                }
                Thread.sleep(20);
            }
            throw new AssertionError("timed out waiting for frame; received " + received);
        }
    }

    @BeforeEach
    void setUp(@TempDir Path dir) throws Exception {
        fenceVerify = mock(FenceAgentVerifyClient.class);
        trellis = mock(TrellisApiClient.class);
        when(fenceVerify.verify(eq(groveId), any())).thenReturn(true);
        when(trellis.agentStatus(groveId)).thenReturn(TrellisApiClient.AgentStatus.ALLOWED);
        registry = new AcornRegistry(trellis, Clock.systemUTC(), Duration.ofSeconds(60));

        AcornEndpoint endpoint = new AcornEndpoint(registry, fenceVerify, trellis);
        GatewayProperties properties = new GatewayProperties();
        properties.setAcornBindAddress("127.0.0.1");
        properties.setAcornPort(0);
        properties.setAcornCaPath(dir.resolve("gateway-ca.pem").toString());
        server = new AcornListenerConfig().acornServer(properties, endpoint);

        Certificate ca;
        try (var in = Files.newInputStream(Path.of(properties.getAcornCaPath()))) {
            ca = CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        trustStore.setCertificateEntry("ca", ca);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, tmf.getTrustManagers(), null);
        client = HttpClient.newBuilder().sslContext(clientContext).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    private URI uri(String path) {
        return URI.create("wss://localhost:" + server.boundPort() + path);
    }

    private CompletableFuture<WebSocket> connect(FakeDaemon daemon, String authorization, URI uri) {
        return client.newWebSocketBuilder()
                .header("Authorization", authorization)
                .buildAsync(uri, daemon);
    }

    private static String basic(UUID groveId, String secret) {
        return "Basic " + java.util.Base64.getEncoder()
                .encodeToString((groveId + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void daemonConnects_opensStreamsOverTheSocket() throws Exception {
        FakeDaemon daemon = new FakeDaemon();
        WebSocket socket = connect(daemon, basic(groveId, secret), uri("/acorn/v1/connect"))
                .get(10, TimeUnit.SECONDS);

        daemon.await(f -> f.type() == FrameType.HELLO);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (registry.connection(groveId).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(registry.connection(groveId)).isPresent();

        var openFuture = registry.open(groveId, new Messages.OpenExec("cat", Map.of(), ""));
        Frame open = daemon.await(f -> f.type() == FrameType.OPEN_EXEC);
        assertThat(open.streamId()).isEqualTo(1);

        daemon.send(new Frame(FrameType.WINDOW, 1, new Messages.Window(Frame.INITIAL_WINDOW).encode()));
        daemon.send(new Frame(FrameType.OPEN_OK, 1, new byte[0]));
        AcornStream stream = openFuture.get(10, TimeUnit.SECONDS);

        List<String> data = new CopyOnWriteArrayList<>();
        var exit = new CompletableFuture<Long>();
        stream.onData((bytes, stderr) -> {
            data.add(new String(bytes, StandardCharsets.UTF_8));
            stream.consumed(bytes.length);
        });
        stream.onExit(exit::complete);

        stream.send("ping".getBytes(StandardCharsets.UTF_8));
        Frame inbound = daemon.await(f -> f.type() == FrameType.DATA);
        assertThat(new String(inbound.payload(), StandardCharsets.UTF_8)).isEqualTo("ping");

        stream.winch(120, 40);
        Frame winch = daemon.await(f -> f.type() == FrameType.WINCH);
        assertThat((Messages.Winch) Messages.decode(winch.type(), winch.payload()))
                .satisfies(w -> {
                    assertThat(w.cols()).isEqualTo(120);
                    assertThat(w.rows()).isEqualTo(40);
                });

        stream.closeWrite();
        daemon.await(f -> f.type() == FrameType.CLOSE_WRITE);

        daemon.send(new Frame(FrameType.DATA, 1, "pong".getBytes(StandardCharsets.UTF_8)));
        daemon.send(new Frame(FrameType.EXIT, 1, new Messages.Exit(7).encode()));

        assertThat(exit.get(10, TimeUnit.SECONDS)).isEqualTo(7);
        assertThat(data).containsExactly("pong");
        // The consumed "pong" came back to the daemon as WINDOW budget.
        daemon.await(f -> f.type() == FrameType.WINDOW && f.streamId() == 1);
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
    }

    @Test
    void onlyTheConnectPathAnswers() {
        FakeDaemon daemon = new FakeDaemon();

        assertThatThrownBy(() -> connect(daemon, basic(groveId, secret), uri("/anything/else"))
                .get(10, TimeUnit.SECONDS))
                .isInstanceOf(Exception.class);
    }

    @Test
    void badSecretIsRefusedAtTheUpgrade() {
        when(fenceVerify.verify(eq(groveId), eq("wrong"))).thenReturn(false);
        FakeDaemon daemon = new FakeDaemon();

        assertThatThrownBy(() -> connect(daemon, basic(groveId, "wrong"), uri("/acorn/v1/connect"))
                .get(10, TimeUnit.SECONDS))
                .isInstanceOf(Exception.class);
        assertThat(registry.connection(groveId)).isEmpty();
    }
}
