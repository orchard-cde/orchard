package dev.orchard.gateway.relay;

import dev.orchard.gateway.api.RouteConnectionDetails.Pod;
import dev.orchard.gateway.api.GatewayRoute;
import dev.orchard.vine.PodExec;
import dev.orchard.vine.PodRef;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.SignalListener;
import org.apache.sshd.server.channel.ChannelSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(20)
class PodExecCommandTest {

    private static final String DRAIN = (String) ReflectionTestUtils.getField(PodExecCommand.class, "DRAIN");

    private final FakeSession session = new FakeSession();
    private final List<Opened> opened = new CopyOnWriteArrayList<>();
    private final PodExecOpener opener = (pod, argv, stdin, tty) -> {
        opened.add(new Opened(pod, argv, stdin, tty));
        return session;
    };

    private record Opened(PodRef pod, List<String> argv, boolean stdin, boolean tty) {}

    private static GatewayRoute route() {
        return new GatewayRoute(UUID.randomUUID(), UUID.randomUUID(), "FLOURISHING", new Pod("groves", "grove-1", null, null));
    }

    private static List<String> concat(List<String> first, String... rest) {
        return java.util.stream.Stream.concat(first.stream(), java.util.stream.Stream.of(rest)).toList();
    }

    private static List<String> drained(String... exec) {
        return concat(List.of("/bin/sh", "-c", DRAIN, "orchard-exec"), exec);
    }

    @Test
    void ttyRequestEntersALoginShellWithTheClientsTerm() throws Exception {
        Run run = start(route(), RelayCommand.Mode.SHELL, null, "",
                Map.of(Environment.ENV_TERM, "xterm"));
        session.exit(0);

        assertThat(run.awaitExit()).isZero();
        assertThat(opened).containsExactly(new Opened(new PodRef("groves", "grove-1"), List.of(
                "/.orchard/enter", "-e", "TERM=xterm", "/bin/sh", "-l"), true, true));
    }

    @Test
    void execCommandReachesShellUnaltered() throws Exception {
        String command = "echo 'a b' \"$HOME\" $(id); exit 0";
        Run run = start(route(), RelayCommand.Mode.EXEC, command, "", Map.of());
        session.exit(0);

        run.awaitExit();
        assertThat(opened).containsExactly(new Opened(new PodRef("groves", "grove-1"),
                drained("/.orchard/enter", "/bin/sh", "-c", command), true, false));
    }

    @Test
    void execWithAPtyHasNoDrainWrapper() throws Exception {
        Run run = start(route(), RelayCommand.Mode.EXEC, "top", "", Map.of(Environment.ENV_TERM, "vt100"));
        session.exit(0);

        run.awaitExit();
        assertThat(opened).containsExactly(new Opened(new PodRef("groves", "grove-1"),
                List.of("/.orchard/enter", "-e", "TERM=vt100", "/bin/sh", "-c", "top"), true, true));
    }

    @Test
    void shellWithoutAPtyIsDrained() throws Exception {
        Run run = start(route(), RelayCommand.Mode.SHELL, null, "", Map.of());
        session.exit(0);

        run.awaitExit();
        assertThat(opened).containsExactly(new Opened(new PodRef("groves", "grove-1"),
                drained("/.orchard/enter", "/bin/sh", "-l"), true, false));
    }

    @Test
    void exitCodePropagates() throws Exception {
        session.stdout = bytes("out\n");
        session.stderr = bytes("err\n");
        Run run = start(route(), RelayCommand.Mode.EXEC, "exit 7", "", Map.of());
        session.exit(7);

        assertThat(run.awaitExit()).isEqualTo(7);
        assertThat(run.stdout.toString()).isEqualTo("out\n");
        assertThat(run.stderr.toString()).isEqualTo("err\n");
        assertThat(session.closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void clientEofClosesRemoteStdin() throws Exception {
        Run run = start(route(), RelayCommand.Mode.EXEC, "cat", "line\n", Map.of());

        assertThat(session.stdinClosed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(session.stdin.toString()).isEqualTo("line\n");
        session.exit(0);
        assertThat(run.awaitExit()).isZero();
    }

    @Test
    void closingChannelClosesSession() throws Exception {
        Run run = start(route(), RelayCommand.Mode.SHELL, null, null, Map.of(Environment.ENV_TERM, "xterm"));
        awaitOpened();

        run.command.destroy(run.channel);

        assertThat(session.closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void closeWhileOpeningStillClosesSession() throws Exception {
        CountDownLatch opening = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        PodExecCommand command = new PodExecCommand(route(), (Pod) route().details(), RelayCommand.Mode.EXEC, "true", (pod, argv, stdin, tty) -> {
                    opening.countDown();
                    boolean waiting = true;
                    while (waiting) {
                        try {
                            release.await();
                            waiting = false;
                        } catch (InterruptedException e) {
                            // destroy interrupts; the opener finishes regardless
                        }
                    }
                    return session;
                });
        Run run = Run.start(command, "", Map.of());
        assertThat(opening.await(5, TimeUnit.SECONDS)).isTrue();

        command.destroy(run.channel);
        release.countDown();

        assertThat(session.closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void initialWindowSizeAndLaterChangesAreForwarded() throws Exception {
        Map<String, String> env = new HashMap<>(Map.of(Environment.ENV_TERM, "xterm",
                Environment.ENV_COLUMNS, "100", Environment.ENV_LINES, "30"));
        Run run = start(route(), RelayCommand.Mode.SHELL, null, null, env);
        ArgumentCaptor<SignalListener> listener = ArgumentCaptor.forClass(SignalListener.class);
        awaitSize("100x30");
        verify(run.environment).addSignalListener(listener.capture(), eq(Signal.WINCH));

        env.put(Environment.ENV_COLUMNS, "132");
        env.put(Environment.ENV_LINES, "43");
        listener.getValue().signal(run.channel, Signal.WINCH);

        awaitSize("132x43");
        session.exit(0);
        run.awaitExit();
    }

    @Test
    void remoteExitWhileTheClientIsStillSending() throws Exception {
        session.stdinFailure = new IOException("Pod exec has ended");
        Run run = start(route(), RelayCommand.Mode.EXEC, "head -c 1", "x".repeat(100_000), Map.of());
        session.exit(5);

        assertThat(run.awaitExit()).isEqualTo(5);
        assertThat(run.stderr.toString()).isEmpty();
    }

    @Test
    void openFailureExits255WithMessage() throws Exception {
        PodExecCommand command = new PodExecCommand(route(), (Pod) route().details(), RelayCommand.Mode.EXEC, "true", (pod, argv, stdin, tty) -> {
                    throw new IOException("Pod exec could not start in groves/grove-1: HTTP 404");
                });
        Run run = Run.start(command, "", Map.of());

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.stderr.toString()).contains("HTTP 404");
    }

    @Test
    void lostStreamExits255WithMessage() throws Exception {
        Run run = start(route(), RelayCommand.Mode.EXEC, "true", "", Map.of());
        session.exitCode.completeExceptionally(new IOException("Pod exec stream failed: reset"));

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.stderr.toString()).isEqualTo("Pod exec stream failed: reset\n");
    }

    @Test
    void outputThatCannotBeDeliveredIsNotReportedAsSuccess() throws Exception {
        session.stdout = bytes("out\n");
        PodExecCommand command = new PodExecCommand(route(), (Pod) route().details(), RelayCommand.Mode.EXEC, "cat big", opener);
        CompletableFuture<Integer> exit = new CompletableFuture<>();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        command.setInputStream(bytes(""));
        command.setOutputStream(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("no window space");
            }
        });
        command.setErrorStream(err);
        command.setExitCallback((code, message, closeImmediately) -> exit.complete(code));
        Environment environment = mock(Environment.class);
        when(environment.getEnv()).thenReturn(Map.of());
        session.exit(0);
        command.start(mock(ChannelSession.class), environment);

        assertThat(exit.get(5, TimeUnit.SECONDS)).isEqualTo(255);
        assertThat(err.toString()).isEqualTo("output was lost: no window space\n");
    }

    /** A session left open after a failed write would take no more output and never end. */
    @Test
    void aFailedWriteClosesTheSessionWhileTheProcessRuns() throws Exception {
        session.stderr = bytes("err\n");
        PodExecCommand command = new PodExecCommand(route(), (Pod) route().details(), RelayCommand.Mode.SHELL, null, opener);
        CompletableFuture<Integer> exit = new CompletableFuture<>();
        command.setInputStream(new BlockingInputStream());
        command.setOutputStream(new ByteArrayOutputStream());
        command.setErrorStream(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("no window space");
            }
        });
        command.setExitCallback((code, message, closeImmediately) -> exit.complete(code));
        Environment environment = mock(Environment.class);
        when(environment.getEnv()).thenReturn(Map.of(Environment.ENV_TERM, "xterm"));
        command.start(mock(ChannelSession.class), environment);

        assertThat(exit.get(5, TimeUnit.SECONDS)).isEqualTo(255);
        assertThat(session.closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void sftpIsRefusedWithoutOpening() throws Exception {
        Run run = start(route(), RelayCommand.Mode.SUBSYSTEM, "sftp", "", Map.of());

        assertThat(run.awaitExit()).isEqualTo(1);
        assertThat(run.stderr.toString()).isEqualTo("sftp is not available for container groves\n");
        assertThat(opened).isEmpty();
    }

    /** The drain script, run by the local shell. */
    @Test
    void drainPassesTheStatusThroughAfterTakingUnreadInput() throws Exception {
        Process process = drain("head -c 1 >/dev/null; exit 5");
        try (OutputStream in = process.getOutputStream()) {
            in.write(new byte[4 << 20]);
        }

        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isEqualTo(5);
    }

    @Test
    void drainDoesNotWaitForAClientThatSendsNothing() throws Exception {
        Process process = drain("exit 3");

        assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isEqualTo(3);
        process.getOutputStream().close();
    }

    private static Process drain(String script) throws IOException {
        return new ProcessBuilder("/bin/sh", "-c", DRAIN, "orchard-exec", "/bin/sh", "-c", script)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    @Test
    void theRoutesUserAndFolderReachTheEntryScript() throws Exception {
        GatewayRoute route = new GatewayRoute(UUID.randomUUID(), UUID.randomUUID(), "FLOURISHING",
                new Pod("groves", "grove-1", "vscode", "/workspaces/p"));

        Run run = start(route, RelayCommand.Mode.EXEC, "id", "", Map.of());
        session.exit(0);

        assertThat(run.awaitExit()).isZero();
        assertThat(opened).containsExactly(new Opened(new PodRef("groves", "grove-1"), drained(
                "/.orchard/enter", "-u", "vscode", "-w", "/workspaces/p", "/bin/sh", "-c", "id"), true, false));
    }

    @Test
    void aPodIsNamedByItsNamespaceAndName() {
        Pod pod = new Pod("groves", "grove-1", null, null);

        assertThat(pod.containerId()).isEqualTo("groves/grove-1");
        assertThat(pod.runtime()).isNull();
    }

    @Test
    @Timeout(10)
    void routeNamingNoPod_exits255() throws Exception {
        GatewayRoute route = new GatewayRoute(UUID.randomUUID(), UUID.randomUUID(), "FLOURISHING",
                new Pod("groves", null, null, null));

        Run run = start(route, RelayCommand.Mode.EXEC, "true", "", Map.of());

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.stderr.toString()).isEqualTo("pod route for grove " + route.groveId() + " names no pod\n");
        assertThat(opened).isEmpty();
    }

    private Run start(GatewayRoute route, RelayCommand.Mode mode, String command, String stdin,
                      Map<String, String> env) throws IOException {
        return Run.start(new PodExecCommand(route, (Pod) route.details(), mode, command, opener), stdin, env);
    }

    private void awaitOpened() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (opened.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(opened).isNotEmpty();
    }

    private void awaitSize(String size) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!session.sizes.contains(size) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(session.sizes).contains(size);
    }

    private static InputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private record Run(PodExecCommand command, ChannelSession channel, Environment environment,
                       ByteArrayOutputStream stdout, ByteArrayOutputStream stderr, CompletableFuture<Integer> exit) {

        /** A null {@code stdin} is a client that has sent nothing and not closed. */
        static Run start(PodExecCommand command, String stdin, Map<String, String> env) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            CompletableFuture<Integer> exit = new CompletableFuture<>();
            command.setInputStream(stdin == null ? new BlockingInputStream() : bytes(stdin));
            command.setOutputStream(out);
            command.setErrorStream(err);
            command.setExitCallback((code, message, closeImmediately) -> exit.complete(code));
            Environment environment = mock(Environment.class);
            when(environment.getEnv()).thenReturn(env);
            ChannelSession channel = mock(ChannelSession.class);
            command.start(channel, environment);
            return new Run(command, channel, environment, out, err, exit);
        }

        int awaitExit() throws Exception {
            return exit.get(5, TimeUnit.SECONDS);
        }
    }

    private static final class BlockingInputStream extends InputStream {
        @Override
        public int read() throws IOException {
            try {
                Thread.sleep(Long.MAX_VALUE);
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return -1;
        }
    }

    private static final class FakeSession implements PodExec.Session {
        final ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        final CountDownLatch stdinClosed = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final CompletableFuture<Integer> exitCode = new CompletableFuture<>();
        final List<String> sizes = new CopyOnWriteArrayList<>();
        volatile InputStream stdout = InputStream.nullInputStream();
        volatile InputStream stderr = InputStream.nullInputStream();
        volatile IOException stdinFailure;

        void exit(int code) {
            exitCode.complete(code);
        }

        @Override
        public OutputStream stdin() {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (stdinFailure != null) {
                        throw stdinFailure;
                    }
                    stdin.write(b, off, len);
                }

                @Override
                public void close() {
                    stdinClosed.countDown();
                }
            };
        }

        @Override
        public InputStream stdout() {
            return stdout;
        }

        @Override
        public InputStream stderr() {
            return stderr;
        }

        @Override
        public CompletableFuture<Integer> exitCode() {
            return exitCode;
        }

        @Override
        public void resize(int columns, int rows) {
            sizes.add(columns + "x" + rows);
        }

        @Override
        public void close() {
            exitCode.completeExceptionally(new IOException("closed"));
            closed.countDown();
        }
    }
}
