package dev.orchard.gateway.relay;

import dev.orchard.core.model.RouteConnectionDetails.Vm;
import dev.orchard.core.model.RouteConnectionDetails.Container;
import dev.orchard.core.model.RouteConnectionDetails.Pod;
import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.GatewayRoute;
import dev.orchard.gateway.auth.KeyAuthenticator;
import dev.orchard.gateway.config.GatewayProperties;
import dev.orchard.vine.FakeExecServer;
import dev.orchard.vine.KubernetesRetry;
import dev.orchard.vine.PodExec;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.channel.StreamingChannel;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.command.AbstractCommandSupport;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A real MINA client that stops reading for longer than MINA's wait for window space. Without
 * the unlimited wait GroveRelayServer sets on its listener, the gateway's writes give up and output is lost.
 */
@Timeout(60)
class PausedClientTest {

    private static final int OUTPUT = 512 * 1024;
    private static final Duration SHORT_WAIT = Duration.ofMillis(200);
    /** Past the short wait, and past any fixed delay a relay gives its pumps once the process is done. */
    private static final long PAUSE_MS = 4_000;

    enum Relayed { POD, CONTAINER, VM }

    @TempDir
    Path tempDir;

    private final List<AutoCloseable> closeables = new ArrayList<>();

    @AfterEach
    void stop() throws Exception {
        for (AutoCloseable closeable : closeables.reversed()) {
            closeable.close();
        }
    }

    /** The control: MINA's own behaviour, which the other test must change. */
    @ParameterizedTest
    @EnumSource(Relayed.class)
    void outputIsLostWhenTheWaitForTheClientRunsOut(Relayed relayed) throws Exception {
        SshServer gateway = gateway(relayed);

        assertThat(readAfterAPause(gateway).length).isLessThan(OUTPUT);
    }

    @ParameterizedTest
    @EnumSource(Relayed.class)
    void aPausedClientReceivesEverything(Relayed relayed) throws Exception {
        SshServer gateway = gateway(relayed);
        waitForTheClient(gateway);

        assertThat(readAfterAPause(gateway)).isEqualTo(output());
    }

    /** Waiting without limit must not strand the writer once the client has gone. */
    @ParameterizedTest
    @EnumSource(Relayed.class)
    void closingTheChannelStillWakesABlockedWriter(Relayed relayed) throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        SshServer gateway = gateway(relayed, ended);
        waitForTheClient(gateway);
        ClientSession session = connect(gateway);
        ChannelExec channel = open(session);
        Thread.sleep(500);

        channel.close(false);

        assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(Relayed.class)
    void disconnectingStillWakesABlockedWriter(Relayed relayed) throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        SshServer gateway = gateway(relayed, ended);
        waitForTheClient(gateway);
        ClientSession session = connect(gateway);
        open(session);
        Thread.sleep(500);

        session.close(true);

        assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
    }

    /** The setting GroveRelayServer makes; GroveRelayServerTest checks that it does. */
    private static void waitForTheClient(SshServer server) {
        CoreModuleProperties.WAIT_FOR_SPACE_TIMEOUT.set(server, Duration.ofDays(365));
    }

    private static byte[] output() {
        byte[] bytes = new byte[OUTPUT];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i % 251);
        }
        return bytes;
    }

    private byte[] readAfterAPause(SshServer gateway) throws Exception {
        ChannelExec channel = open(connect(gateway));
        Thread.sleep(PAUSE_MS);
        byte[] received = channel.getInvertedOut().readAllBytes();
        channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10_000);
        return received;
    }

    private ClientSession connect(SshServer gateway) throws Exception {
        SshClient client = SshClient.setUpDefaultClient();
        CoreModuleProperties.WINDOW_SIZE.set(client, 32 * 1024L);
        CoreModuleProperties.MAX_PACKET_SIZE.set(client, 8 * 1024L);
        client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        client.start();
        closeables.add(client::stop);
        ClientSession session = client.connect("grove", "127.0.0.1", gateway.getPort()).verify(10_000).getSession();
        session.addPasswordIdentity("x");
        session.auth().verify(10_000);
        return session;
    }

    private static ChannelExec open(ClientSession session) throws IOException {
        ChannelExec channel = session.createExecChannel("cat big");
        channel.setStreaming(StreamingChannel.Streaming.Sync);
        channel.open().verify(10_000);
        return channel;
    }

    private SshServer gateway(Relayed relayed) throws Exception {
        return gateway(relayed, new CountDownLatch(1));
    }

    /** A server that relays every exec to a process writing {@link #output()}; MINA's wait cut short. */
    private SshServer gateway(Relayed relayed, CountDownLatch ended) throws Exception {
        SshServer server = server("gateway-host-key");
        CoreModuleProperties.WAIT_FOR_SPACE_TIMEOUT.set(server, SHORT_WAIT);
        GatewayRoute route = route(relayed);
        server.setPasswordAuthenticator((user, password, session) -> {
            session.setAttribute(KeyAuthenticator.ROUTE_KEY, route);
            return true;
        });
        CommandFactory commands = switch (relayed) {
            case POD -> {
                FakeExecServer cluster = cluster();
                yield (channel, command) -> new PodExecCommand(route, (Pod) route.details(), RelayCommand.Mode.EXEC, command,
                        pod -> new PodExec(cluster.client(), pod, KubernetesRetry.DEFAULT)) {
                    @Override
                    public void run() {
                        super.run();
                        ended.countDown();
                    }
                };
            }
            case CONTAINER -> {
                // A stand-in daemon on a real acorn connection: answers OPEN_EXEC, then feeds
                // output() as DATA only as fast as the gateway returns WINDOW budget, like the
                // Go agent's flow control does. A paused client therefore stalls the feeder too.
                dev.orchard.gateway.acorn.AcornRegistry registry = new dev.orchard.gateway.acorn.AcornRegistry(
                    org.mockito.Mockito.mock(dev.orchard.gateway.api.TrellisApiClient.class),
                    java.time.Clock.systemUTC(), Duration.ofSeconds(60));
                FakeTransport transport = new FakeTransport();
                java.util.concurrent.atomic.AtomicReference<dev.orchard.gateway.acorn.AcornConnection> self =
                    new java.util.concurrent.atomic.AtomicReference<>();
                dev.orchard.gateway.acorn.AcornConnection conn = new dev.orchard.gateway.acorn.AcornConnection(
                    route.groveId(), transport,
                    () -> registry.register(self.get()), () -> registry.unregister(route.groveId(), self.get()));
                self.set(conn);
                conn.start();
                agentSend(conn, new dev.orchard.gateway.acorn.protocol.Frame(
                    dev.orchard.gateway.acorn.protocol.FrameType.HELLO_OK, 0,
                    new dev.orchard.gateway.acorn.protocol.Messages.HelloOk(1, "fake", "linux", "amd64", 0).encode()));
                Thread.ofVirtual().name("fake-agent").start(() -> feedLikeAnAgent(conn, transport));
                yield (channel, command) -> new AcornCommand(route, registry, RelayCommand.Mode.EXEC, command) {
                    @Override
                    public void run() {
                        super.run();
                        ended.countDown();
                    }
                };
            }
            case VM -> {
                SeedlingRelay relay = vmRelay();
                yield (channel, command) -> new RelayCommand(relay, RelayCommand.Mode.EXEC, command) {
                    @Override
                    public void run() {
                        super.run();
                        ended.countDown();
                    }
                };
            }
        };
        server.setCommandFactory(commands);
        server.start();
        return server;
    }

    private SshServer server(String hostKey) throws IOException {
        SshServer server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(tempDir.resolve(hostKey)));
        closeables.add(() -> server.stop(true));
        return server;
    }

    private GatewayRoute route(Relayed relayed) throws IOException {
        String state = "FLOURISHING";
        return switch (relayed) {
            case POD -> new GatewayRoute(UUID.randomUUID(), UUID.randomUUID(), state, new Pod("groves", "grove-1", null, null));
            case CONTAINER -> new GatewayRoute(UUID.randomUUID(), UUID.randomUUID(), state, new Container(ContainerRuntime.DOCKER, "c0ffee", null, null, null));
            case VM -> new GatewayRoute(UUID.randomUUID(), UUID.randomUUID(), state, new Vm("127.0.0.1", seedling().getPort()));
        };
    }

    private SshServer seedling;

    private SshServer seedling() throws IOException {
        if (seedling == null) {
            seedling = server("seedling-host-key");
            seedling.setPublickeyAuthenticator((user, key, session) -> true);
            seedling.setCommandFactory((channel, command) -> new AbstractCommandSupport(command, null) {
                @Override
                public void run() {
                    try (OutputStream out = getOutputStream()) {
                        out.write(output());
                        out.flush();
                    } catch (IOException e) {
                        log.warn("seedling write failed: {}", e.toString());
                    }
                    onExit(0);
                }
            });
            seedling.start();
        }
        return seedling;
    }

    private SeedlingRelay vmRelay() throws Exception {
        KeyPair key = new net.i2p.crypto.eddsa.KeyPairGenerator().generateKeyPair();
        Path keyFile = tempDir.resolve("orchard_ed25519");
        try (var out = Files.newOutputStream(keyFile)) {
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(key, "test", null, out);
        }
        GatewayProperties properties = new GatewayProperties();
        properties.setInternalSshKeyPath(keyFile.toString());
        SshClient client = SshClient.setUpDefaultClient();
        SeedlingRelay relay = new SeedlingRelay(client, properties, new PodRelay(properties),
            org.mockito.Mockito.mock(dev.orchard.gateway.acorn.AcornRegistry.class));
        relay.start();
        closeables.add(client::stop);
        return relay;
    }

    /** Records the frames the gateway sends to the stand-in daemon. */
    private static final class FakeTransport implements dev.orchard.gateway.acorn.AcornConnection.Transport {
        final List<byte[]> sent = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public void send(byte[] frameBytes) {
            sent.add(frameBytes);
        }

        @Override
        public void close() {
        }

        List<dev.orchard.gateway.acorn.protocol.Frame> frames() {
            return sent.stream().map(dev.orchard.gateway.acorn.protocol.Frame::decode).toList();
        }
    }

    private static void agentSend(dev.orchard.gateway.acorn.AcornConnection conn,
                                  dev.orchard.gateway.acorn.protocol.Frame frame) {
        conn.onBytes(frame.encoded());
    }

    /** Plays the daemon: OPEN_OK, then output() under WINDOW pacing, then EXIT and CLOSE_WRITE. */
    private static void feedLikeAnAgent(dev.orchard.gateway.acorn.AcornConnection conn, FakeTransport transport) {
        try {
            dev.orchard.gateway.acorn.protocol.Frame open = awaitFrame(transport,
                f -> f.type() == dev.orchard.gateway.acorn.protocol.FrameType.OPEN_EXEC);
            int id = open.streamId();
            agentSend(conn, new dev.orchard.gateway.acorn.protocol.Frame(
                dev.orchard.gateway.acorn.protocol.FrameType.WINDOW, id,
                new dev.orchard.gateway.acorn.protocol.Messages.Window(
                    dev.orchard.gateway.acorn.protocol.Frame.INITIAL_WINDOW).encode()));
            agentSend(conn, new dev.orchard.gateway.acorn.protocol.Frame(
                dev.orchard.gateway.acorn.protocol.FrameType.OPEN_OK, id, new byte[0]));

            byte[] out = output();
            int sentBytes = 0;
            while (sentBytes < out.length && !conn.isClosed()) {
                long granted = dev.orchard.gateway.acorn.protocol.Frame.INITIAL_WINDOW;
                for (var frame : transport.frames()) {
                    if (frame.type() == dev.orchard.gateway.acorn.protocol.FrameType.WINDOW && frame.streamId() == id) {
                        granted += ((dev.orchard.gateway.acorn.protocol.Messages.Window)
                            dev.orchard.gateway.acorn.protocol.Messages.decode(frame.type(), frame.payload())).budget();
                    }
                }
                long allowed = granted - sentBytes;
                if (allowed <= 0) {
                    Thread.sleep(5);
                    continue;
                }
                int n = (int) Math.min(Math.min(allowed, 32 * 1024L), out.length - sentBytes);
                agentSend(conn, new dev.orchard.gateway.acorn.protocol.Frame(
                    dev.orchard.gateway.acorn.protocol.FrameType.DATA, id,
                    java.util.Arrays.copyOfRange(out, sentBytes, sentBytes + n)));
                sentBytes += n;
            }
            if (!conn.isClosed()) {
                agentSend(conn, new dev.orchard.gateway.acorn.protocol.Frame(
                    dev.orchard.gateway.acorn.protocol.FrameType.EXIT, id,
                    new dev.orchard.gateway.acorn.protocol.Messages.Exit(0).encode()));
                agentSend(conn, new dev.orchard.gateway.acorn.protocol.Frame(
                    dev.orchard.gateway.acorn.protocol.FrameType.CLOSE_WRITE, id, new byte[0]));
            }
        } catch (Exception ignored) {
            // The gateway side went away (paused client timeout, channel close); the feeder ends.
        }
    }

    private static dev.orchard.gateway.acorn.protocol.Frame awaitFrame(
            FakeTransport transport, java.util.function.Predicate<dev.orchard.gateway.acorn.protocol.Frame> wanted)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (var frame : transport.frames()) {
                if (wanted.test(frame)) {
                    return frame;
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("timed out waiting for a frame from the gateway");
    }

    /** A cluster whose every exec writes {@link #output()} and succeeds. */
    private FakeExecServer cluster() throws IOException {
        FakeExecServer cluster = new FakeExecServer(tempDir);
        closeables.add(cluster);
        cluster.onOpen = exec -> {
            exec.out(output());
            exec.exit(0);
        };
        return cluster;
    }
}
