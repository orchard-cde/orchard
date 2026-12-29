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
import org.apache.sshd.common.channel.PtyMode;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.SignalListener;
import org.apache.sshd.server.channel.ChannelSession;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Drives {@link AcornCommand} against a scripted stand-in acorn daemon on the far end of a
 * real {@link AcornConnection}: the test feeds agent frames in and asserts on the frames the
 * gateway sends back, exactly as the Go daemon would see them.
 */
class AcornCommandTest {

    /** Records every frame the gateway writes to the daemon. */
    static final class FakeTransport implements AcornConnection.Transport {
        final List<byte[]> sent = new CopyOnWriteArrayList<>();

        @Override
        public void send(byte[] frameBytes) {
            sent.add(frameBytes);
        }

        @Override
        public void close() {
        }

        List<Frame> frames() {
            return sent.stream().map(Frame::decode).toList();
        }

        Frame await(PredicateFrame wanted, String what) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                for (Frame frame : frames()) {
                    if (wanted.test(frame)) {
                        return frame;
                    }
                }
                Thread.sleep(10);
            }
            throw new AssertionError("timed out waiting for " + what + "; gateway sent " + frames());
        }
    }

    @FunctionalInterface
    interface PredicateFrame {
        boolean test(Frame frame);
    }

    /** The daemon end: a registered connection plus helpers to play agent frames into it. */
    static final class FakeAgent {
        final UUID groveId = UUID.randomUUID();
        final FakeTransport transport = new FakeTransport();
        final AcornRegistry registry;
        final AcornConnection connection;

        FakeAgent() {
            registry = new AcornRegistry(mock(TrellisApiClient.class), Clock.systemUTC(), Duration.ofSeconds(60));
            AtomicReference<AcornConnection> self = new AtomicReference<>();
            connection = new AcornConnection(groveId, transport,
                () -> registry.register(self.get()), () -> registry.unregister(groveId, self.get()));
            self.set(connection);
            try {
                connection.start();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
            send(new Frame(FrameType.HELLO_OK, 0, new Messages.HelloOk(1, "fake", "linux", "amd64", 0).encode()));
        }

        void send(Frame frame) {
            connection.onBytes(frame.encoded());
        }

        Frame awaitOpen() throws InterruptedException {
            return transport.await(f -> f.type().code() >= FrameType.OPEN_SHELL.code()
                && f.type().code() <= FrameType.OPEN_TCP.code(), "OPEN frame");
        }

        void acceptOpen(int streamId) {
            send(new Frame(FrameType.WINDOW, streamId, new Messages.Window(Frame.INITIAL_WINDOW).encode()));
            send(new Frame(FrameType.OPEN_OK, streamId, new byte[0]));
        }

        void refuseOpen(int streamId, String message) {
            send(new Frame(FrameType.OPEN_ERR, streamId,
                new Messages.OpenErr(Messages.CODE_UNSUPPORTED, message).encode()));
        }

        void data(int streamId, String text) {
            send(new Frame(FrameType.DATA, streamId, text.getBytes(StandardCharsets.UTF_8)));
        }

        void stderr(int streamId, String text) {
            send(new Frame(FrameType.STDERR, streamId, text.getBytes(StandardCharsets.UTF_8)));
        }

        void exit(int streamId, long status) {
            send(new Frame(FrameType.EXIT, streamId, new Messages.Exit(status).encode()));
        }

        void closeWrite(int streamId) {
            send(new Frame(FrameType.CLOSE_WRITE, streamId, new byte[0]));
        }
    }

    /** A real {@link Environment} the test can mutate and fire signals through. */
    static final class FakeEnvironment implements Environment {
        final Map<String, String> env = new HashMap<>();
        final List<SignalListener> listeners = new CopyOnWriteArrayList<>();

        @Override
        public Map<String, String> getEnv() {
            return env;
        }

        @Override
        public Map<PtyMode, Integer> getPtyModes() {
            return Map.of();
        }

        @Override
        public void addSignalListener(SignalListener listener, Collection<Signal> signals) {
            listeners.add(listener);
        }

        @Override
        public void removeSignalListener(SignalListener listener) {
            listeners.remove(listener);
        }

        void fire(Signal signal) {
            for (SignalListener listener : listeners) {
                listener.signal(null, signal);
            }
        }
    }

    private record Run(FakeEnvironment environment, ByteArrayOutputStream stdout, ByteArrayOutputStream stderr,
                       CompletableFuture<Integer> exit) {
        int awaitExit() throws Exception {
            return exit.get(10, TimeUnit.SECONDS);
        }

        String out() {
            return stdout.toString(StandardCharsets.UTF_8);
        }

        String err() {
            return stderr.toString(StandardCharsets.UTF_8);
        }
    }

    private static GatewayRoute route(UUID groveId) {
        return new GatewayRoute(groveId, UUID.randomUUID(), "FLOURISHING",
            new Container(ContainerRuntime.PODMAN, "c0ffee", "vscode", "/workspaces/app", "unix:///run/podman.sock"));
    }

    private static Run start(AcornCommand command, InputStream stdin, FakeEnvironment env) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        CompletableFuture<Integer> exit = new CompletableFuture<>();
        command.setInputStream(stdin);
        command.setOutputStream(out);
        command.setErrorStream(err);
        command.setExitCallback((code, message, closeImmediately) -> exit.complete(code));
        command.start(mock(ChannelSession.class), env);
        return new Run(env, out, err, exit);
    }

    private static InputStream blockingStdin() {
        CountDownLatch closed = new CountDownLatch(1);
        return new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    closed.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return read();
            }

            @Override
            public void close() {
                closed.countDown();
            }
        };
    }

    @Test
    void exec_deliversStdoutStderrAndExitStatus() throws Exception {
        FakeAgent agent = new FakeAgent();
        FakeEnvironment env = new FakeEnvironment();
        env.env.put("FOO", "bar");
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "cat");
        Run run = start(command, blockingStdin(), env);

        Frame open = agent.awaitOpen();
        assertThat(open.type()).isEqualTo(FrameType.OPEN_EXEC);
        assertThat((Messages.OpenExec) Messages.decode(open.type(), open.payload())).satisfies(o -> {
            assertThat(o.command()).isEqualTo("cat");
            assertThat(o.env()).containsEntry("FOO", "bar");
            assertThat(o.cwd()).isEqualTo("/workspaces/app");
        });

        agent.acceptOpen(open.streamId());
        agent.data(open.streamId(), "hello\n");
        agent.stderr(open.streamId(), "warn");
        agent.exit(open.streamId(), 7);
        agent.closeWrite(open.streamId());

        assertThat(run.awaitExit()).isEqualTo(7);
        assertThat(run.out()).isEqualTo("hello\n");
        assertThat(run.err()).isEqualTo("warn");
    }

    @Test
    void sshEof_sendsCloseWrite_andOutputStillArrives() throws Exception {
        FakeAgent agent = new FakeAgent();
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "cat");
        Run run = start(command, new ByteArrayInputStream("input".getBytes(StandardCharsets.UTF_8)), new FakeEnvironment());

        Frame open = agent.awaitOpen();
        agent.acceptOpen(open.streamId());

        // The client's stdin reaches the daemon as DATA, then EOF as CLOSE_WRITE.
        Frame data = agent.transport.await(f -> f.type() == FrameType.DATA, "DATA from the client stdin");
        assertThat(new String(data.payload(), StandardCharsets.UTF_8)).isEqualTo("input");
        agent.transport.await(f -> f.type() == FrameType.CLOSE_WRITE, "CLOSE_WRITE after stdin EOF");

        // Output produced after that EOF is still delivered, with the exit status.
        agent.data(open.streamId(), "echoed");
        agent.exit(open.streamId(), 0);
        agent.closeWrite(open.streamId());

        assertThat(run.awaitExit()).isEqualTo(0);
        assertThat(run.out()).isEqualTo("echoed");
    }

    @Test
    void shell_sendsOpenShellWithSize_andWindowChangeSendsWinch() throws Exception {
        FakeAgent agent = new FakeAgent();
        FakeEnvironment env = new FakeEnvironment();
        env.env.put(Environment.ENV_TERM, "xterm-256color");
        env.env.put(Environment.ENV_COLUMNS, "100");
        env.env.put(Environment.ENV_LINES, "40");
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.SHELL, null);
        Run run = start(command, blockingStdin(), env);

        Frame open = agent.awaitOpen();
        assertThat(open.type()).isEqualTo(FrameType.OPEN_SHELL);
        assertThat((Messages.OpenShell) Messages.decode(open.type(), open.payload())).satisfies(o -> {
            assertThat(o.term()).isEqualTo("xterm-256color");
            assertThat(o.cols()).isEqualTo(100);
            assertThat(o.rows()).isEqualTo(40);
        });
        agent.acceptOpen(open.streamId());

        env.env.put(Environment.ENV_COLUMNS, "120");
        env.env.put(Environment.ENV_LINES, "50");
        env.fire(Signal.WINCH);

        Frame winch = agent.transport.await(f -> f.type() == FrameType.WINCH, "WINCH after window change");
        assertThat((Messages.Winch) Messages.decode(winch.type(), winch.payload())).satisfies(w -> {
            assertThat(w.cols()).isEqualTo(120);
            assertThat(w.rows()).isEqualTo(50);
        });

        agent.data(open.streamId(), "$ ");
        agent.exit(open.streamId(), 0);
        agent.closeWrite(open.streamId());

        assertThat(run.awaitExit()).isEqualTo(0);
        assertThat(run.out()).isEqualTo("$ ");
    }

    @Test
    void sftpSubsystem_isAccepted() throws Exception {
        FakeAgent agent = new FakeAgent();
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.SUBSYSTEM, "sftp");
        Run run = start(command, blockingStdin(), new FakeEnvironment());

        Frame open = agent.awaitOpen();
        assertThat(open.type()).isEqualTo(FrameType.OPEN_SFTP);
        agent.acceptOpen(open.streamId());
        agent.data(open.streamId(), "sftp-bytes");
        agent.closeWrite(open.streamId());

        assertThat(run.awaitExit()).isEqualTo(0);
        assertThat(run.out()).isEqualTo("sftp-bytes");
    }

    @Test
    void notConnected_failsWithTheMessageAndNonZeroExit() throws Exception {
        AcornRegistry empty = new AcornRegistry(mock(TrellisApiClient.class), Clock.systemUTC(), Duration.ofSeconds(60));
        AcornCommand command = new AcornCommand(route(UUID.randomUUID()), empty, RelayCommand.Mode.EXEC, "cat");
        Run run = start(command, blockingStdin(), new FakeEnvironment());

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.err()).contains("acorn is not connected");
    }

    @Test
    void openRefused_surfacesTheAgentsMessage() throws Exception {
        FakeAgent agent = new FakeAgent();
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "cat");
        Run run = start(command, blockingStdin(), new FakeEnvironment());

        Frame open = agent.awaitOpen();
        agent.refuseOpen(open.streamId(), "dial refused");

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.err()).contains("dial refused");
    }

    @Test
    void consumptionReturnsBudgetOnlyAfterTheClientTakesTheBytes() throws Exception {
        FakeAgent agent = new FakeAgent();
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "cat");

        CountDownLatch release = new CountDownLatch(1);
        List<byte[]> received = new CopyOnWriteArrayList<>();
        OutputStream gatedOut = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                received.add(java.util.Arrays.copyOfRange(b, off, off + len));
            }
        };
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        CompletableFuture<Integer> exit = new CompletableFuture<>();
        command.setInputStream(blockingStdin());
        command.setOutputStream(gatedOut);
        command.setErrorStream(err);
        command.setExitCallback((code, message, closeImmediately) -> exit.complete(code));
        command.start(mock(ChannelSession.class), new FakeEnvironment());

        Frame open = agent.awaitOpen();
        agent.acceptOpen(open.streamId());
        agent.data(open.streamId(), "chunk");

        // While the SSH client has not taken the bytes, no WINDOW budget comes back.
        Thread.sleep(300);
        assertThat(agent.transport.frames()).noneMatch(f -> f.type() == FrameType.WINDOW && f.streamId() == open.streamId());

        release.countDown();
        Frame window = agent.transport.await(f -> f.type() == FrameType.WINDOW && f.streamId() == open.streamId(),
            "WINDOW after the client took the bytes");
        assertThat(((Messages.Window) Messages.decode(window.type(), window.payload())).budget()).isEqualTo(5);

        agent.exit(open.streamId(), 0);
        agent.closeWrite(open.streamId());
        assertThat(exit.get(10, TimeUnit.SECONDS)).isEqualTo(0);
    }
}
