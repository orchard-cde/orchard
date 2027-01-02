package org.orchard.gateway.relay;

import org.orchard.core.model.ContainerRuntime;
import org.orchard.core.model.GatewayRoute;
import org.orchard.core.model.RouteConnectionDetails.Container;
import org.orchard.gateway.acorn.AcornConnection;
import org.orchard.gateway.acorn.AcornRegistry;
import org.orchard.gateway.acorn.AcornStream;
import org.orchard.gateway.acorn.protocol.Messages;
import org.orchard.gateway.api.TrellisApiClient;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.channel.ChannelSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

/**
 * The gateway against the real Go agent, {@code orchard-acorn serve}, over its stdio. Skipped
 * when the agent cannot be built (no Go toolchain, or its sources are not beside this module).
 */
class AcornAgentInteropTest {

    @TempDir
    static Path buildDir;

    private static Path binary;
    private static String unavailable;

    private final UUID groveId = UUID.randomUUID();
    private final AcornCommandTest.FakeEnvironment environment = new AcornCommandTest.FakeEnvironment();
    private Process agent;
    private AcornRegistry registry;
    private AcornConnection connection;

    @BeforeAll
    static void buildAgent() throws InterruptedException {
        Path sources = Path.of("..", "acorn").toAbsolutePath().normalize();
        if (!Files.isRegularFile(sources.resolve("go.mod"))) {
            unavailable = "no acorn sources at " + sources;
            return;
        }
        Path out = buildDir.resolve("orchard-acorn");
        Path log = buildDir.resolve("go-build.log");
        try {
            Process build = new ProcessBuilder("go", "build", "-o", out.toString(), "./cmd/orchard-acorn")
                    .directory(sources.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            if (!build.waitFor(5, TimeUnit.MINUTES)) {
                build.destroyForcibly();
                unavailable = "go build did not finish in 5 minutes";
            } else if (build.exitValue() != 0) {
                unavailable = "go build failed: " + Files.readString(log);
            } else {
                binary = out;
            }
        } catch (IOException e) {
            unavailable = "cannot run go build: " + e.getMessage();
        }
    }

    @BeforeEach
    void connect() throws Exception {
        assumeTrue(binary != null, unavailable);
        ProcessBuilder serve = new ProcessBuilder(binary.toString(), "serve")
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        // A home of the test's own, whose .profile only a login shell reads.
        Path home = Files.createTempDirectory(buildDir, "home");
        Files.writeString(home.resolve(".profile"), "FROM_PROFILE=yes\n");
        serve.environment().put("HOME", home.toString());
        agent = serve.start();
        OutputStream toAgent = agent.getOutputStream();
        registry = new AcornRegistry(mock(TrellisApiClient.class), Clock.systemUTC(), Duration.ofSeconds(60));
        AtomicReference<AcornConnection> self = new AtomicReference<>();
        connection = new AcornConnection(groveId, new AcornConnection.Transport() {
            @Override
            public void send(byte[] frameBytes) throws IOException {
                toAgent.write(frameBytes);
                toAgent.flush();
            }

            @Override
            public void close() {
                agent.destroy();
            }
        }, () -> registry.register(self.get()), () -> registry.unregister(groveId, self.get()));
        self.set(connection);
        connection.start();
        InputStream fromAgent = agent.getInputStream();
        Thread.ofVirtual().start(() -> {
            byte[] buffer = new byte[8192];
            try {
                int n;
                while ((n = fromAgent.read(buffer)) >= 0) {
                    connection.onBytes(java.util.Arrays.copyOf(buffer, n));
                }
            } catch (IOException ended) {
                // The agent was stopped.
            }
            connection.onTransportClosed();
        });
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (registry.connection(groveId).isEmpty() && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertThat(registry.connection(groveId)).as("HELLO_OK from the agent").isPresent();
    }

    @AfterEach
    void stop() {
        if (connection != null) {
            connection.close();
        }
        if (agent != null) {
            agent.destroyForcibly();
        }
    }

    private record Run(AcornCommand command, ByteArrayOutputStream stdout, ByteArrayOutputStream stderr,
                       CompletableFuture<Integer> exit) {
        int awaitExit() throws Exception {
            return exit.get(20, TimeUnit.SECONDS);
        }
    }

    private Run start(RelayCommand.Mode mode, String command, InputStream stdin) throws IOException {
        GatewayRoute route = new GatewayRoute(groveId, UUID.randomUUID(), "FLOURISHING",
                new Container(ContainerRuntime.DOCKER, "c0ffee", null, null, null));
        AcornCommand acorn = new AcornCommand(route, registry, mode, command);
        Run run = new Run(acorn, new ByteArrayOutputStream(), new ByteArrayOutputStream(), new CompletableFuture<>());
        acorn.setInputStream(stdin);
        acorn.setOutputStream(run.stdout());
        acorn.setErrorStream(run.stderr());
        acorn.setExitCallback((code, message, now) -> run.exit().complete(code));
        acorn.start(mock(ChannelSession.class), environment);
        return run;
    }

    /** What {@code ssh -T <grove> < script.sh} gets: a shell request with no pty-req. */
    @Test
    void shellWithoutAPty_isALoginShellReadingStdin_withStderrApart() throws Exception {
        // A TERM variable alone asks for no terminal.
        environment.env.put(Environment.ENV_TERM, "xterm");
        Run run = start(RelayCommand.Mode.SHELL, null, new ByteArrayInputStream(("""
                if [ -t 0 ] || [ -t 1 ] || [ -t 2 ]; then echo tty; else echo pipes; fi
                echo "$FROM_PROFILE $TERM"
                echo oops >&2
                exit 7
                """).getBytes(StandardCharsets.UTF_8)));

        assertThat(run.awaitExit()).isEqualTo(7);
        assertThat(run.stdout().toString()).isEqualTo("pipes\nyes xterm\n");
        assertThat(run.stderr().toString()).isEqualTo("oops\n");
    }

    @Test
    void shellWithoutAPty_endsAtStdinEof() throws Exception {
        Run run = start(RelayCommand.Mode.SHELL, null,
                new ByteArrayInputStream("echo last\n".getBytes(StandardCharsets.UTF_8)));

        assertThat(run.awaitExit()).isZero();
        assertThat(run.stdout().toString()).isEqualTo("last\n");
    }

    @Test
    void shellWithoutAPty_takesWindowChangesAndSignals() throws Exception {
        PipedOutputStream client = new PipedOutputStream();
        Run run = start(RelayCommand.Mode.SHELL, null, new PipedInputStream(client));
        client.write("echo up\n".getBytes(StandardCharsets.UTF_8));
        client.flush();
        awaitStdout(run, "up\n");

        environment.env.put(Environment.ENV_COLUMNS, "120");
        environment.env.put(Environment.ENV_LINES, "50");
        environment.fire(Signal.WINCH);
        client.write("echo still\n".getBytes(StandardCharsets.UTF_8));
        client.flush();
        awaitStdout(run, "up\nstill\n");

        environment.fire(Signal.TERM);
        assertThat(run.awaitExit()).isEqualTo(128 + 15);
        assertThat(connection.isClosed()).isFalse();
    }

    private static void awaitStdout(Run run, String expected) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!run.stdout().toString().equals(expected) && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertThat(run.stdout().toString()).isEqualTo(expected);
    }

    private Run exec(String command, String stdin) throws IOException {
        return start(RelayCommand.Mode.EXEC, command,
                new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void execOutputAndExitStatus_thenAnotherStreamOnTheSameConnection() throws Exception {
        Run first = exec("cat; printf oops >&2; exit 7", "hello");

        assertThat(first.awaitExit()).isEqualTo(7);
        assertThat(first.stdout().toString()).isEqualTo("hello");
        assertThat(first.stderr().toString()).isEqualTo("oops");
        // MINA destroys the command after its exit.
        first.command().destroy(mock(ChannelSession.class));

        // Stdin EOF after the command has gone, the case that used to end the session.
        Run second = exec("printf again", "ignored");
        assertThat(second.awaitExit()).isZero();
        assertThat(second.stdout().toString()).isEqualTo("again");
        assertThat(connection.isClosed()).isFalse();
    }

    @Test
    void closingARunningStream_andConcurrentOpens_keepTheConnection() throws Exception {
        CompletableFuture<Void> running = new CompletableFuture<>();
        AcornStream stream = registry.open(groveId,
                        new Messages.OpenExec("echo up; exec sleep 30", java.util.Map.of(), ""))
                .get(10, TimeUnit.SECONDS);
        stream.onData((bytes, stderr) -> running.complete(null));
        running.get(10, TimeUnit.SECONDS);

        stream.close();
        List<Run> runs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            runs.add(exec("printf " + i, ""));
        }

        for (int i = 0; i < runs.size(); i++) {
            assertThat(runs.get(i).awaitExit()).isZero();
            assertThat(runs.get(i).stdout().toString()).isEqualTo(Integer.toString(i));
        }
        assertThat(connection.isClosed()).isFalse();
    }

    @Test
    void sftpCompletes() throws Exception {
        PipedOutputStream client = new PipedOutputStream();
        Run sftp = start(RelayCommand.Mode.SUBSYSTEM, "sftp", new PipedInputStream(client));
        client.write(new byte[]{0, 0, 0, 5, 1, 0, 0, 0, 3}); // SSH_FXP_INIT, version 3
        client.flush();
        // Like a real client, see the reply before EOF: the agent can drop a reply that
        // EOF overtakes.
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (sftp.stdout().size() < 5 && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        client.close();

        assertThat(sftp.awaitExit()).isZero();
        byte[] reply = sftp.stdout().toByteArray();
        assertThat(reply).hasSizeGreaterThan(4);
        assertThat(reply[4]).isEqualTo((byte) 2); // SSH_FXP_VERSION
        assertThat(connection.isClosed()).isFalse();
    }

    @Test
    void forwardedConnection_roundTripsAndCompletes() throws Exception {
        try (ServerSocket target = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (Socket socket = target.accept()) {
                    socket.getInputStream().transferTo(socket.getOutputStream());
                } catch (IOException ignored) {
                    // Asserted by the client side.
                }
            });
            AcornStream stream = registry.open(groveId,
                    new Messages.OpenTcp(target.getInetAddress().getHostAddress(), target.getLocalPort()))
                    .get(10, TimeUnit.SECONDS);
            ByteArrayOutputStream echoed = new ByteArrayOutputStream();
            CompletableFuture<Void> closed = new CompletableFuture<>();
            stream.onData((bytes, stderr) -> {
                echoed.writeBytes(bytes);
                stream.consumed(bytes.length);
            });
            stream.onCloseWrite(() -> {
            });
            stream.onClose(() -> closed.complete(null));

            byte[] big = new byte[600_000]; // past the window, so WINDOW has to work both ways
            new java.util.Random(1).nextBytes(big);
            stream.send(big);
            stream.closeWrite();

            closed.get(20, TimeUnit.SECONDS);
            assertThat(echoed.toByteArray()).isEqualTo(big);
        }
        assertThat(exec("true", "").awaitExit()).isZero();
    }
}
