package dev.orchard.gateway.relay;

import dev.orchard.gateway.api.RouteConnectionDetails.Vm;
import dev.orchard.gateway.api.RouteConnectionDetails.Container;
import dev.orchard.gateway.api.RouteConnectionDetails.Pod;
import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.gateway.api.GatewayRoute;
import dev.orchard.gateway.auth.KeyAuthenticator;
import dev.orchard.gateway.config.GatewayProperties;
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
import java.util.concurrent.CompletableFuture;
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
            case POD -> (channel, command) -> new PodExecCommand(route, (Pod) route.details(), RelayCommand.Mode.EXEC, command, (pod, argv, stdin, tty) -> podSession()) {
                @Override
                public void run() {
                    super.run();
                    ended.countDown();
                }
            };
            case CONTAINER -> (channel, command) -> new ContainerExecCommand(route, (Container) route.details(), RelayCommand.Mode.EXEC, command, (argv, env) -> finishedProcess()) {
                @Override
                public void run() {
                    super.run();
                    ended.countDown();
                }
            };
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
            case POD -> new GatewayRoute(UUID.randomUUID(), UUID.randomUUID(), state, new Pod(ContainerRuntime.DOCKER, "c0ffee", null, null, "groves", "grove-1"));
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
        SeedlingRelay relay = new SeedlingRelay(client, properties);
        relay.start();
        closeables.add(client::stop);
        return relay;
    }

    private static Process finishedProcess() {
        InputStream stdout = new ByteArrayInputStream(output());
        return new Process() {
            @Override
            public OutputStream getOutputStream() {
                return OutputStream.nullOutputStream();
            }

            @Override
            public InputStream getInputStream() {
                return stdout;
            }

            @Override
            public InputStream getErrorStream() {
                return InputStream.nullInputStream();
            }

            @Override
            public int waitFor() {
                return 0;
            }

            @Override
            public int exitValue() {
                return 0;
            }

            @Override
            public void destroy() {
            }
        };
    }

    private static PodExec.Session podSession() {
        InputStream stdout = new ByteArrayInputStream(output());
        CompletableFuture<Integer> exit = CompletableFuture.completedFuture(0);
        return new PodExec.Session() {
            @Override
            public OutputStream stdin() {
                return OutputStream.nullOutputStream();
            }

            @Override
            public InputStream stdout() {
                return stdout;
            }

            @Override
            public InputStream stderr() {
                return InputStream.nullInputStream();
            }

            @Override
            public CompletableFuture<Integer> exitCode() {
                return exit;
            }

            @Override
            public void resize(int columns, int rows) {
            }

            @Override
            public void close() {
            }
        };
    }
}
