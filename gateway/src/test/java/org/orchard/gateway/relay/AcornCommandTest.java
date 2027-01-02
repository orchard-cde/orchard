package org.orchard.gateway.relay;

import org.orchard.core.model.ContainerRuntime;
import org.orchard.core.model.GatewayRoute;
import org.orchard.core.model.RouteConnectionDetails.Container;
import org.orchard.gateway.acorn.AcornConnection;
import org.orchard.gateway.acorn.AcornRegistry;
import org.orchard.gateway.acorn.protocol.Frame;
import org.orchard.gateway.acorn.protocol.FrameType;
import org.orchard.gateway.acorn.protocol.Messages;
import org.orchard.gateway.api.TrellisApiClient;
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
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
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
import static org.mockito.Mockito.when;

/**
 * Drives {@link AcornCommand} against a scripted stand-in acorn daemon on the far end of a
 * real {@link AcornConnection}: the test feeds agent frames in and asserts on the frames the
 * gateway sends back, exactly as the Go daemon would see them.
 */
class AcornCommandTest {

    /** Records every frame the gateway writes to the daemon. */
    static final class FakeTransport implements AcornConnection.Transport {
        final List<byte[]> sent = new CopyOnWriteArrayList<>();
        volatile Consumer<Frame> agent = frame -> {
        };

        @Override
        public void send(byte[] frameBytes) {
            sent.add(frameBytes);
            agent.accept(Frame.decode(frameBytes));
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
        /** Streams this agent has sent its one CLOSE (or a STREAM_ERR) on. */
        private final Set<Integer> agentClosed = ConcurrentHashMap.newKeySet();
        /** The real agent replies asynchronously, never from inside the gateway's send. */
        private final ExecutorService replies = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "fake-agent");
            thread.setDaemon(true);
            return thread;
        });

        FakeAgent() {
            registry = new AcornRegistry(mock(TrellisApiClient.class), Clock.systemUTC(), Duration.ofSeconds(60));
            AtomicReference<AcornConnection> self = new AtomicReference<>();
            connection = new AcornConnection(groveId, transport,
                () -> registry.register(self.get()), () -> registry.unregister(groveId, self.get()));
            self.set(connection);
            // Contract rule 3: a CLOSE from the gateway is answered with CLOSE, after
            // whatever output was already in flight (rule 4).
            transport.agent = frame -> {
                if (frame.type() == FrameType.CLOSE && agentClosed.add(frame.streamId())) {
                    replies.execute(() -> {
                        data(frame.streamId(), "late");
                        exit(frame.streamId(), 137);
                        send(new Frame(FrameType.CLOSE, frame.streamId(), new byte[0]));
                    });
                }
            };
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

        void close(int streamId) {
            agentClosed.add(streamId);
            send(new Frame(FrameType.CLOSE, streamId, new byte[0]));
        }

        /** How the agent completes a shell, exec or sftp stream: EXIT then CLOSE. */
        void complete(int streamId, long status) {
            exit(streamId, status);
            close(streamId);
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

        final Map<PtyMode, Integer> ptyModes = new LinkedHashMap<>();

        @Override
        public Map<PtyMode, Integer> getPtyModes() {
            return ptyModes;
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

    static GatewayRoute route(UUID groveId) {
        return new GatewayRoute(groveId, UUID.randomUUID(), "FLOURISHING",
            new Container(ContainerRuntime.PODMAN, "c0ffee", "vscode", "/workspaces/app", "unix:///run/podman.sock"));
    }

    private static Run start(AcornCommand command, InputStream stdin, FakeEnvironment env) throws Exception {
        return start(command, stdin, env, mock(ChannelSession.class));
    }

    private static ChannelSession ptyChannel() {
        PtyAwareChannelSession channel = mock(PtyAwareChannelSession.class);
        when(channel.ptyRequested()).thenReturn(true);
        return channel;
    }

    private static Run start(AcornCommand command, InputStream stdin, FakeEnvironment env, ChannelSession channel)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        CompletableFuture<Integer> exit = new CompletableFuture<>();
        command.setInputStream(stdin);
        command.setOutputStream(out);
        command.setErrorStream(err);
        command.setExitCallback((code, message, closeImmediately) -> exit.complete(code));
        command.start(channel, env);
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
        agent.complete(open.streamId(), 7);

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
        agent.complete(open.streamId(), 0);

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
        Run run = start(command, blockingStdin(), env, ptyChannel());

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
        agent.complete(open.streamId(), 0);

        assertThat(run.awaitExit()).isEqualTo(0);
        assertThat(run.out()).isEqualTo("$ ");
    }

    @Test
    void shellWithoutAPty_sendsOpenExecOfTheLoginShell() throws Exception {
        FakeAgent agent = new FakeAgent();
        FakeEnvironment env = new FakeEnvironment();
        env.env.put(Environment.ENV_TERM, "xterm");
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.SHELL, null);
        start(command, blockingStdin(), env);

        Frame open = agent.awaitOpen();
        assertThat(open.type()).isEqualTo(FrameType.OPEN_EXEC);
        assertThat((Messages.OpenExec) Messages.decode(open.type(), open.payload()))
            .isEqualTo(new Messages.OpenExec("exec /bin/sh -l", Map.of(Environment.ENV_TERM, "xterm"), "/workspaces/app"));
        command.destroy(mock(ChannelSession.class));
    }

    @Test
    void execWithAPty_sendsOpenShellWithTheCommand() throws Exception {
        FakeAgent agent = new FakeAgent();
        FakeEnvironment env = new FakeEnvironment();
        env.env.put(Environment.ENV_TERM, "xterm");
        env.env.put(Environment.ENV_COLUMNS, "100");
        env.env.put(Environment.ENV_LINES, "40");
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "tty");
        Run run = start(command, blockingStdin(), env, ptyChannel());

        Frame open = agent.awaitOpen();
        assertThat(open.type()).isEqualTo(FrameType.OPEN_SHELL);
        assertThat((Messages.OpenShell) Messages.decode(open.type(), open.payload())).satisfies(o -> {
            assertThat(o.command()).isEqualTo("tty");
            assertThat(o.term()).isEqualTo("xterm");
            assertThat(o.cols()).isEqualTo(100);
            assertThat(o.rows()).isEqualTo(40);
            assertThat(o.cwd()).isEqualTo("/workspaces/app");
        });
        agent.acceptOpen(open.streamId());
        agent.complete(open.streamId(), 3);

        assertThat(run.awaitExit()).isEqualTo(3);
    }

    @Test
    void execWithOnlyATermVariable_sendsOpenExec() throws Exception {
        FakeAgent agent = new FakeAgent();
        FakeEnvironment env = new FakeEnvironment();
        env.env.put(Environment.ENV_TERM, "xterm");
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "cat");
        start(command, blockingStdin(), env);

        assertThat(agent.awaitOpen().type()).isEqualTo(FrameType.OPEN_EXEC);
        command.destroy(mock(ChannelSession.class));
    }

    @Test
    void anEmptyExecCommandWithAPty_doesNotBecomeALoginShell() throws Exception {
        FakeAgent agent = new FakeAgent();
        FakeEnvironment env = new FakeEnvironment();
        env.env.put(Environment.ENV_TERM, "xterm");
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "");
        start(command, blockingStdin(), env, ptyChannel());

        assertThat(agent.awaitOpen().type()).isEqualTo(FrameType.OPEN_EXEC);
        command.destroy(mock(ChannelSession.class));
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
        agent.complete(open.streamId(), 0);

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
        assertThat(((Messages.Window) Messages.decode(window.type(), window.payload())).budget()).isEqualTo(5 + 64);

        agent.complete(open.streamId(), 0);
        assertThat(exit.get(10, TimeUnit.SECONDS)).isEqualTo(0);
    }

    private static Run exec(FakeAgent agent, String command) throws Exception {
        return start(new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, command),
            blockingStdin(), new FakeEnvironment());
    }

    @Test
    void exitStatusComesAfterAllOutput_whenTheAgentOnlySendsExitAndClose() throws Exception {
        FakeAgent agent = new FakeAgent();
        Run run = exec(agent, "seq");
        Frame open = agent.awaitOpen();
        agent.acceptOpen(open.streamId());
        for (int i = 0; i < 100; i++) {
            agent.data(open.streamId(), "x");
        }
        agent.complete(open.streamId(), 3);

        assertThat(run.awaitExit()).isEqualTo(3);
        assertThat(run.out()).isEqualTo("x".repeat(100));
        agent.transport.await(f -> f.type() == FrameType.CLOSE, "CLOSE reply");
        assertThat(agent.connection.isClosed()).isFalse();
    }

    @Test
    void closeWithoutAnExitStatus_isNotReportedAsSuccess() throws Exception {
        FakeAgent agent = new FakeAgent();
        Run run = exec(agent, "true");
        Frame open = agent.awaitOpen();
        agent.acceptOpen(open.streamId());
        agent.close(open.streamId());

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.err()).contains("without an exit status");
    }

    @Test
    void outputIsFlushedWhileTheShellStillRuns() throws Exception {
        FakeAgent agent = new FakeAgent();
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.SHELL, null);
        CompletableFuture<String> flushed = new CompletableFuture<>();
        ByteArrayOutputStream out = new ByteArrayOutputStream() {
            @Override
            public void flush() {
                if (size() > 0) {
                    flushed.complete(toString(StandardCharsets.UTF_8));
                }
            }
        };
        command.setInputStream(blockingStdin());
        command.setOutputStream(out);
        command.setErrorStream(new ByteArrayOutputStream());
        command.setExitCallback((code, message, closeImmediately) -> {
        });
        command.start(mock(ChannelSession.class), new FakeEnvironment());
        Frame open = agent.awaitOpen();
        agent.acceptOpen(open.streamId());
        agent.data(open.streamId(), "$ ");

        assertThat(flushed.get(10, TimeUnit.SECONDS)).isEqualTo("$ ");
        command.destroy(mock(ChannelSession.class));
    }

    @Test
    void sshSignal_isForwardedAsSignal() throws Exception {
        FakeAgent agent = new FakeAgent();
        FakeEnvironment env = new FakeEnvironment();
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "sleep 9");
        Run run = start(command, blockingStdin(), env);
        Frame open = agent.awaitOpen();
        agent.acceptOpen(open.streamId());
        // A round trip through the command proves it has taken the opened stream.
        agent.data(open.streamId(), "up");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (run.out().isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }

        env.fire(Signal.INT);

        Frame signal = agent.transport.await(f -> f.type() == FrameType.SIGNAL, "SIGNAL");
        assertThat(((Messages.Signal) Messages.decode(signal.type(), signal.payload())).name()).isEqualTo("INT");
        agent.complete(open.streamId(), 130);
        assertThat(run.awaitExit()).isEqualTo(130);
    }

    @Test
    void destroy_closesOnlyThatStream() throws Exception {
        FakeAgent agent = new FakeAgent();
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "sleep 9");
        start(command, blockingStdin(), new FakeEnvironment());
        Frame first = agent.awaitOpen();
        agent.acceptOpen(first.streamId());
        Run other = exec(agent, "echo");
        Frame second = agent.transport.await(f -> f.type() == FrameType.OPEN_EXEC && f.streamId() != first.streamId(),
            "second OPEN_EXEC");
        agent.acceptOpen(second.streamId());

        command.destroy(mock(ChannelSession.class));

        agent.transport.await(f -> f.type() == FrameType.CLOSE && f.streamId() == first.streamId(), "CLOSE");
        Thread.sleep(200); // the agent's reply and late frames arrive
        agent.data(second.streamId(), "still here");
        agent.complete(second.streamId(), 0);
        assertThat(other.awaitExit()).isEqualTo(0);
        assertThat(other.out()).isEqualTo("still here");
        assertThat(agent.connection.isClosed()).isFalse();
    }

    @Test
    void destroyWhileTheOpenIsPending_cancelsItOnTheAgent() throws Exception {
        FakeAgent agent = new FakeAgent();
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, "sleep 9");
        start(command, blockingStdin(), new FakeEnvironment());
        Frame open = agent.awaitOpen();

        command.destroy(mock(ChannelSession.class));

        agent.transport.await(f -> f.type() == FrameType.CLOSE && f.streamId() == open.streamId(), "CLOSE");
        agent.acceptOpen(open.streamId()); // lost the race: ignored
        assertThat(agent.connection.isClosed()).isFalse();
    }

    @Test
    void anOversizedCommand_failsTheChannelInsteadOfHanging() throws Exception {
        FakeAgent agent = new FakeAgent();
        Run run = exec(agent, "x".repeat(Messages.MAX_STRING + 1));

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.err()).contains("field_too_large");
        assertThat(agent.connection.isClosed()).isFalse();
    }

    @Test
    void ptyModesUseTheirSshCodes_andTheLoginNameIsNotForwardedAsUser() throws Exception {
        FakeAgent agent = new FakeAgent();
        FakeEnvironment env = new FakeEnvironment();
        env.ptyModes.put(PtyMode.ECHO, 1);
        env.env.put(Environment.ENV_USER, "grove-login-name");
        env.env.put("FOO", "bar");
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.SHELL, null);
        start(command, blockingStdin(), env, ptyChannel());

        Frame open = agent.awaitOpen();
        Messages.OpenShell shell = (Messages.OpenShell) Messages.decode(open.type(), open.payload());
        assertThat(shell.ptyModes()).containsExactly(53, 0, 0, 0, 1, 0);
        assertThat(shell.env()).containsEntry("FOO", "bar").doesNotContainKey("USER");
        command.destroy(mock(ChannelSession.class));
    }

    @Test
    void aCloseWriteFromTheAgent_doesNotHoldBackTheClose() throws Exception {
        FakeAgent agent = new FakeAgent();
        Run run = exec(agent, "true");
        Frame open = agent.awaitOpen();
        agent.acceptOpen(open.streamId());
        agent.closeWrite(open.streamId());
        agent.complete(open.streamId(), 5);

        assertThat(run.awaitExit()).isEqualTo(5);
    }

    @Test
    void aWindowChangeWhileTheOpenIsPending_isNotLost() throws Exception {
        FakeAgent agent = new FakeAgent();
        FakeEnvironment env = new FakeEnvironment();
        AcornCommand command = new AcornCommand(route(agent.groveId), agent.registry, RelayCommand.Mode.SHELL, null);
        start(command, blockingStdin(), env, ptyChannel());
        Frame open = agent.awaitOpen();

        env.env.put(Environment.ENV_COLUMNS, "132");
        env.env.put(Environment.ENV_LINES, "43");
        env.fire(Signal.WINCH);
        agent.acceptOpen(open.streamId());

        Frame winch = agent.transport.await(f -> f.type() == FrameType.WINCH, "WINCH");
        assertThat((Messages.Winch) Messages.decode(winch.type(), winch.payload()))
            .isEqualTo(new Messages.Winch(132, 43));
        command.destroy(mock(ChannelSession.class));
    }
}
