package dev.orchard.gateway.relay;

import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.GatewayRoute;
import dev.orchard.core.model.RouteConnectionDetails.Container;
import dev.orchard.gateway.acorn.AcornConnection;
import dev.orchard.gateway.acorn.AcornRegistry;
import dev.orchard.gateway.acorn.protocol.Frame;
import dev.orchard.gateway.acorn.protocol.FrameType;
import dev.orchard.gateway.acorn.protocol.Messages;
import dev.orchard.gateway.api.TrellisApiClient;
import dev.orchard.gateway.auth.KeyAuthenticator;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * A grove whose daemon stops reading its link must hurt only that grove: nothing the SSH side
 * does for its channels may wait for the acorn socket, because MINA's I/O threads are shared.
 */
@Timeout(60)
class StalledAcornLinkTest {

    /** A daemon whose link can be paused: {@code send} then blocks, as a full socket does, until closed. */
    private static final class StallableDaemon implements AcornConnection.Transport {
        final UUID groveId = UUID.randomUUID();
        final AtomicInteger opened = new AtomicInteger();
        private final CountDownLatch dropped = new CountDownLatch(1);
        private final boolean completesExecs;
        private final ExecutorService replies = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "stallable-daemon");
            thread.setDaemon(true);
            return thread;
        });
        private final AcornConnection connection;
        private volatile boolean stalled;

        StallableDaemon(AcornRegistry registry, boolean completesExecs) throws IOException {
            this.completesExecs = completesExecs;
            AtomicReference<AcornConnection> self = new AtomicReference<>();
            connection = new AcornConnection(groveId, this,
                    () -> registry.register(self.get()), () -> registry.unregister(groveId, self.get()));
            self.set(connection);
            connection.start();
            deliver(new Frame(FrameType.HELLO_OK, 0, new Messages.HelloOk(1, "fake", "linux", "amd64", 0).encode()));
        }

        private void deliver(Frame frame) {
            connection.onBytes(frame.encoded());
        }

        @Override
        public void send(byte[] frameBytes) throws IOException {
            if (stalled) {
                try {
                    dropped.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("link dropped");
            }
            Frame frame = Frame.decode(frameBytes);
            if (frame.type() != FrameType.OPEN_EXEC) {
                return;
            }
            int id = frame.streamId();
            replies.execute(() -> {
                deliver(new Frame(FrameType.OPEN_OK, id, new byte[0]));
                opened.incrementAndGet();
                if (completesExecs) {
                    deliver(new Frame(FrameType.EXIT, id, new Messages.Exit(0).encode()));
                    deliver(new Frame(FrameType.CLOSE, id, new byte[0]));
                }
            });
        }

        @Override
        public void close() {
            dropped.countDown();
        }
    }

    private static final int STALLED_SESSIONS = 8;

    @TempDir
    Path tempDir;

    private final AcornRegistry registry =
            new AcornRegistry(mock(TrellisApiClient.class), Clock.systemUTC(), Duration.ofSeconds(60));
    private StallableDaemon groveA;
    private StallableDaemon groveB;
    private SshServer gateway;
    private SshClient client;

    @BeforeEach
    void start() throws Exception {
        groveA = new StallableDaemon(registry, false);
        groveB = new StallableDaemon(registry, true);
    }

    @AfterEach
    void stop() throws Exception {
        // Unblocks anything still waiting on a paused link before the servers go.
        groveA.close();
        groveB.close();
        if (client != null) {
            client.stop();
        }
        if (gateway != null) {
            gateway.stop(true);
        }
    }

    @Test
    void aStalledGroveDoesNotFreezeAnotherGrovesSessions() throws Exception {
        startSsh();
        List<ClientSession> sessions = new ArrayList<>();
        for (int i = 0; i < STALLED_SESSIONS; i++) {
            ClientSession session = connect("a");
            exec(session);
            sessions.add(session);
        }
        await(() -> groveA.opened.get() == STALLED_SESSIONS);
        Thread.sleep(200); // every command has taken its stream

        groveA.stalled = true;
        for (ClientSession session : sessions) {
            session.close(true);
        }
        Thread.sleep(1_000); // the gateway tears those channels down

        ChannelExec other = exec(connect("b"));
        assertThat(other.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 5_000))
                .contains(ClientChannelEvent.CLOSED);
        assertThat(other.getExitStatus()).isZero();
    }

    @Test
    void destroyReturnsPromptlyWhenTheDaemonIsStalled() throws Exception {
        AcornCommand command = new AcornCommand(route(groveA.groveId), registry, RelayCommand.Mode.EXEC, "sleep 9");
        command.setInputStream(new ByteArrayInputStream(new byte[0]));
        command.setOutputStream(new ByteArrayOutputStream());
        command.setErrorStream(new ByteArrayOutputStream());
        command.setExitCallback((code, message, closeImmediately) -> {
        });
        command.start(mock(ChannelSession.class), new AcornCommandTest.FakeEnvironment());
        await(() -> groveA.opened.get() == 1);
        Thread.sleep(200);
        groveA.stalled = true;

        CompletableFuture<Void> destroyed = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                command.destroy(mock(ChannelSession.class));
                destroyed.complete(null);
            } catch (Exception e) {
                destroyed.completeExceptionally(e);
            }
        });

        destroyed.get(2, TimeUnit.SECONDS);
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static GatewayRoute route(UUID groveId) {
        return new GatewayRoute(groveId, UUID.randomUUID(), "FLOURISHING",
                new Container(ContainerRuntime.PODMAN, "c0ffee", null, null, null));
    }

    private void startSsh() throws IOException {
        gateway = SshServer.setUpDefaultServer();
        gateway.setHost("127.0.0.1");
        gateway.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(tempDir.resolve("host-key")));
        // Few shared I/O threads, so a handful of blocked ones is all of them.
        gateway.setNioWorkers(2);
        GatewayRoute routeA = route(groveA.groveId);
        GatewayRoute routeB = route(groveB.groveId);
        gateway.setPasswordAuthenticator((user, password, session) -> {
            session.setAttribute(KeyAuthenticator.ROUTE_KEY, user.equals("a") ? routeA : routeB);
            return true;
        });
        gateway.setCommandFactory((channel, command) -> new AcornCommand(
                channel.getSession().getAttribute(KeyAuthenticator.ROUTE_KEY), registry,
                RelayCommand.Mode.EXEC, command));
        gateway.start();
        client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        client.start();
    }

    private ClientSession connect(String user) throws Exception {
        ClientSession session = client.connect(user, "127.0.0.1", gateway.getPort()).verify(5_000).getSession();
        session.addPasswordIdentity("x");
        session.auth().verify(5_000);
        return session;
    }

    private static ChannelExec exec(ClientSession session) throws IOException {
        ChannelExec channel = session.createExecChannel("sleep 9");
        channel.open().verify(5_000);
        return channel;
    }
}
