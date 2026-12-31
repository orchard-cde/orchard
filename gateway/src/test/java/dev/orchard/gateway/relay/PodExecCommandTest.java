package dev.orchard.gateway.relay;

import dev.orchard.core.model.RouteConnectionDetails.Pod;
import dev.orchard.core.model.GatewayRoute;
import dev.orchard.vine.FakeExecServer;
import dev.orchard.vine.KubernetesRetry;
import dev.orchard.vine.PodExec;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.SignalListener;
import org.apache.sshd.server.channel.ChannelSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(20)
class PodExecCommandTest {

    private static final String WRAPPER = (String) ReflectionTestUtils.getField(PodExecCommand.class, "WRAPPER");
    private static final String GROVE_POD = "/api/v1/namespaces/groves/pods/grove-1/exec";

    @TempDir
    Path home;

    private FakeExecServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = new FakeExecServer(home);
    }

    @AfterEach
    void stopServer() {
        server.close();
    }

    private static GatewayRoute route() {
        return new GatewayRoute(UUID.randomUUID(), UUID.randomUUID(), "FLOURISHING", new Pod("groves", "grove-1", null, null));
    }

    private static List<String> concat(List<String> first, String... rest) {
        return Stream.concat(first.stream(), Stream.of(rest)).toList();
    }

    /** The argv of the last exec: the wrapper, that exec's nonce, then {@code exec}. */
    private List<String> wrapped(String... exec) {
        return concat(List.of("/bin/sh", "-c", WRAPPER, "orchard-exec", nonce()), exec);
    }

    private String nonce() {
        return server.execs.getLast().argv.get(4);
    }

    /** One exec of the grove's pod was asked for, with stdin. */
    private void assertOneExec(List<String> argv, boolean tty) {
        assertThat(server.execs).singleElement().satisfies(exec -> {
            assertThat(exec.path).isEqualTo(GROVE_POD);
            assertThat(exec.argv).isEqualTo(argv);
            assertThat(exec.stdin).isTrue();
            assertThat(exec.tty).isEqualTo(tty);
        });
    }

    @Test
    void ttyRequestEntersALoginShellWithTheClientsTerm() throws Exception {
        server.onOpen = exec -> exec.exit(0);
        Run run = startPty(route(), RelayCommand.Mode.SHELL, null, "",
                Map.of(Environment.ENV_TERM, "xterm"));

        assertThat(run.awaitExit()).isZero();
        assertOneExec(List.of("/.orchard/enter", "-e", "TERM=xterm", "/bin/sh", "-l"), true);
    }

    @Test
    void execCommandReachesShellUnaltered() throws Exception {
        String command = "echo 'a b' \"$HOME\" $(id); exit 0 & a+b%20";
        server.onOpen = exec -> exec.exit(0);
        Run run = start(route(), RelayCommand.Mode.EXEC, command, "", Map.of());

        run.awaitExit();
        assertOneExec(wrapped("/.orchard/enter", "/bin/sh", "-c", command), false);
    }

    @Test
    void execWithAPtyHasNoWrapper() throws Exception {
        server.onOpen = exec -> exec.exit(0);
        Run run = startPty(route(), RelayCommand.Mode.EXEC, "top", "", Map.of(Environment.ENV_TERM, "vt100"));

        run.awaitExit();
        assertOneExec(List.of("/.orchard/enter", "-e", "TERM=vt100", "/bin/sh", "-c", "top"), true);
    }

    @Test
    void execWithOnlyATermVariableGetsNoPty() throws Exception {
        server.onOpen = exec -> exec.exit(0);
        Run run = start(route(), RelayCommand.Mode.EXEC, "id", "", Map.of(Environment.ENV_TERM, "xterm"));

        run.awaitExit();
        assertOneExec(wrapped("/.orchard/enter", "/bin/sh", "-c", "id"), false);
    }

    @Test
    void shellWithoutAPtyIsWrapped() throws Exception {
        server.onOpen = exec -> exec.exit(0);
        Run run = start(route(), RelayCommand.Mode.SHELL, null, "", Map.of());

        run.awaitExit();
        assertOneExec(wrapped("/.orchard/enter", "/bin/sh", "-l"), false);
    }

    @Test
    void eachSessionHasItsOwnNonce() throws Exception {
        server.onOpen = exec -> exec.exit(0);
        start(route(), RelayCommand.Mode.EXEC, "true", "", Map.of()).awaitExit();
        String first = nonce();
        start(route(), RelayCommand.Mode.EXEC, "true", "", Map.of()).awaitExit();

        assertThat(first).matches("[0-9a-f]{32}").isNotEqualTo(nonce());
    }

    @Test
    void exitCodePropagates() throws Exception {
        server.onOpen = exec -> {
            exec.out("out\n");
            exec.err("err\n");
            exec.exit(7);
        };
        Run run = start(route(), RelayCommand.Mode.EXEC, "exit 7", "", Map.of());

        assertThat(run.awaitExit()).isEqualTo(7);
        assertThat(run.stdout.toString()).isEqualTo("out\n");
        assertThat(run.stderr.toString()).isEqualTo("err\n");
        assertThat(server.awaitExec().closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void clientEofClosesRemoteStdin() throws Exception {
        Run run = start(route(), RelayCommand.Mode.EXEC, "cat", "line\n", Map.of());
        FakeExecServer.Exec exec = server.awaitExec();

        assertThat(exec.stdinClosed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(exec.received.toString()).isEqualTo("line\n");
        exec.exit(0);
        assertThat(run.awaitExit()).isZero();
    }

    @Test
    void closingChannelClosesSession() throws Exception {
        Run run = startPty(route(), RelayCommand.Mode.SHELL, null, null, Map.of(Environment.ENV_TERM, "xterm"));
        FakeExecServer.Exec exec = server.awaitExec();

        run.command.destroy(run.channel);

        assertThat(exec.closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void closeWhileOpeningStillClosesSession() throws Exception {
        CountDownLatch answer = new CountDownLatch(1);
        server.answer = answer;
        Run run = start(route(), RelayCommand.Mode.EXEC, "true", "", Map.of());
        awaitRequest();

        run.command.destroy(run.channel);
        answer.countDown();

        var calls = server.client().getHttpClient().dispatcher();
        long deadline = System.currentTimeMillis() + 5_000;
        while (calls.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(calls.runningCallsCount()).as("open connections").isZero();
    }

    @Test
    void initialWindowSizeAndLaterChangesAreForwarded() throws Exception {
        Map<String, String> env = new HashMap<>(Map.of(Environment.ENV_TERM, "xterm",
                Environment.ENV_COLUMNS, "100", Environment.ENV_LINES, "30"));
        Run run = startPty(route(), RelayCommand.Mode.SHELL, null, null, env);
        FakeExecServer.Exec exec = server.awaitExec();
        ArgumentCaptor<SignalListener> listener = ArgumentCaptor.forClass(SignalListener.class);
        awaitSize(exec, "{\"Width\":100,\"Height\":30}");
        verify(run.environment).addSignalListener(listener.capture(), eq(Signal.WINCH));

        env.put(Environment.ENV_COLUMNS, "132");
        env.put(Environment.ENV_LINES, "43");
        listener.getValue().signal(run.channel, Signal.WINCH);

        awaitSize(exec, "{\"Width\":132,\"Height\":43}");
        exec.exit(0);
        run.awaitExit();
    }

    @Test
    void remoteExitWhileTheClientIsStillSending() throws Exception {
        server.onOpen = exec -> exec.exit(5);
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                return 'x';
            }

            @Override
            public int read(byte[] bytes, int offset, int length) {
                Arrays.fill(bytes, offset, offset + length, (byte) 'x');
                return length;
            }
        };
        Run run = Run.start(command(route(), RelayCommand.Mode.EXEC, "head -c 1"), endless, Map.of());

        assertThat(run.awaitExit()).isEqualTo(5);
        assertThat(run.stderr.toString()).isEmpty();
    }

    @Test
    void openFailureExits255WithMessage() throws Exception {
        server.status = 404;
        Run run = start(route(), RelayCommand.Mode.EXEC, "true", "", Map.of());

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.stderr.toString()).contains("HTTP 404");
    }

    @Test
    void lostStreamExits255WithMessage() throws Exception {
        server.onOpen = FakeExecServer.Exec::hangUp;
        Run run = start(route(), RelayCommand.Mode.EXEC, "true", "", Map.of());

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.stderr.toString()).isEqualTo("Pod exec closed before reporting an exit status\n");
    }

    @Test
    void outputThatCannotBeDeliveredIsNotReportedAsSuccess() throws Exception {
        server.onOpen = exec -> {
            exec.out("out\n");
            exec.exit(0);
        };
        PodExecCommand command = command(route(), RelayCommand.Mode.EXEC, "cat big");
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
        command.start(mock(ChannelSession.class), environment);

        assertThat(exit.get(5, TimeUnit.SECONDS)).isEqualTo(255);
        assertThat(err.toString()).isEqualTo("output was lost: no window space\n");
    }

    /** A session left open after a failed write would take no more output and never end. */
    @Test
    void aFailedWriteClosesTheSessionWhileTheProcessRuns() throws Exception {
        server.onOpen = exec -> exec.err("err\n");
        PodExecCommand command = command(route(), RelayCommand.Mode.SHELL, null);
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
        when(environment.getEnv()).thenReturn(Map.of());
        command.start(mock(ChannelSession.class), environment);

        assertThat(exit.get(5, TimeUnit.SECONDS)).isEqualTo(255);
        assertThat(server.awaitExec().closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void sftpIsRefusedWithoutOpening() throws Exception {
        Run run = start(route(), RelayCommand.Mode.SUBSYSTEM, "sftp", "", Map.of());

        assertThat(run.awaitExit()).isEqualTo(1);
        assertThat(run.stderr.toString()).isEqualTo("sftp is not available for container groves\n");
        assertThat(server.execs).isEmpty();
    }

    /** The wrapper, run by the local shell with its input left open and unread. */
    @Test
    void theWrapperMarksBothStreamsAfterTheCommandsOutput() throws Exception {
        Process process = new ProcessBuilder("/bin/sh", "-c", WRAPPER, "orchard-exec", "abc123",
                "/bin/sh", "-c", "printf out; printf err >&2; exit 5").start();

        assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isEqualTo(5);
        assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .isEqualTo("out\u001eorchard-exit:abc123:5\u001e");
        assertThat(new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8))
                .isEqualTo("err\u001eorchard-exit:abc123:5\u001e");
        process.getOutputStream().close();
    }

    @Test
    void theRoutesUserAndFolderReachTheEntryScript() throws Exception {
        GatewayRoute route = new GatewayRoute(UUID.randomUUID(), UUID.randomUUID(), "FLOURISHING",
                new Pod("groves", "grove-1", "vscode", "/workspaces/p"));
        server.onOpen = exec -> exec.exit(0);

        Run run = start(route, RelayCommand.Mode.EXEC, "id", "", Map.of());

        assertThat(run.awaitExit()).isZero();
        assertOneExec(wrapped("/.orchard/enter", "-u", "vscode", "-w", "/workspaces/p", "/bin/sh", "-c", "id"), false);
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
        assertThat(server.execs).isEmpty();
    }

    /** The exit status is left unreported, as the API server does while input is undelivered. */
    @Test
    void markersOnBothStreamsEndTheSessionWithoutTheServersStatus() throws Exception {
        Run run = startOpen();
        FakeExecServer.Exec exec = server.awaitExec();

        exec.out("out\n" + marker(7));
        exec.err("err\n" + marker(7));

        assertThat(run.awaitExit()).isEqualTo(7);
        assertThat(run.stdout.toString()).isEqualTo("out\n");
        assertThat(run.stderr.toString()).isEqualTo("err\n");
        assertThat(exec.closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void oneMarkerDoesNotEndTheSession() throws Exception {
        Run run = startOpen();
        FakeExecServer.Exec exec = server.awaitExec();

        exec.out("out\n" + marker(7));

        assertThatThrownBy(() -> run.exit.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        exec.err("err\n" + marker(7));
        assertThat(run.awaitExit()).isEqualTo(7);
    }

    /**
     * Output a background process writes after the command has exited is not the session's. It is
     * still read: left on the connection it would hold back the other stream's marker.
     */
    @Test
    void whatFollowsTheMarkerIsReadAndDropped() throws Exception {
        Run run = startOpen();
        FakeExecServer.Exec exec = server.awaitExec();

        exec.out("out\n" + marker(0) + "late");
        for (int i = 0; i < 8; i++) {
            exec.out(new byte[16 * 1024]);
        }
        exec.err(marker(0));

        assertThat(run.awaitExit()).isZero();
        assertThat(run.stdout.toString()).isEqualTo("out\n");
    }

    @Test
    void markersSplitAcrossReadsAreStripped() throws Exception {
        Run run = startOpen();
        FakeExecServer.Exec exec = server.awaitExec();

        for (byte b : ("out" + marker(130)).getBytes(StandardCharsets.UTF_8)) {
            exec.out(new byte[] {b});
        }
        String marked = "err" + marker(130);
        exec.err(marked.substring(0, 10));
        exec.err(marked.substring(10, marked.length() - 1));
        exec.err(marked.substring(marked.length() - 1));

        assertThat(run.awaitExit()).isEqualTo(130);
        assertThat(run.stdout.toString()).isEqualTo("out");
        assertThat(run.stderr.toString()).isEqualTo("err");
    }

    @Test
    void binaryOutputThatLooksLikeAMarkerIsDelivered() throws Exception {
        Run run = startOpen();
        FakeExecServer.Exec exec = server.awaitExec();
        String nonce = nonce();
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (int b = 0; b < 256; b++) {
            data.write(b);
        }
        for (String lookalike : List.of("\u001e", "\u001eorch", "\u001eorchard-exit:" + "0".repeat(32) + ":1\u001e",
                "\u001eorchard-exit:" + nonce + ":\u001e", "\u001eorchard-exit:" + nonce + ":1000\u001e",
                "\u001eorchard-exit:" + nonce + ":1x", "\u001eorchard-exit:" + nonce.substring(1))) {
            data.writeBytes(lookalike.getBytes(StandardCharsets.UTF_8));
        }

        exec.out(data.toByteArray());
        exec.out(marker(0));
        exec.err("\u001eorchard-");
        exec.err(marker(0));

        assertThat(run.awaitExit()).isZero();
        assertThat(run.stdout.toByteArray()).isEqualTo(data.toByteArray());
        assertThat(run.stderr.toString()).isEqualTo("\u001eorchard-");
    }

    @Test
    void onlyWhatCouldBeAMarkerIsHeldBack() throws Exception {
        Run run = startOpen();
        FakeExecServer.Exec exec = server.awaitExec();

        exec.out("name? ");
        awaitOutput(run, "name? ");
        exec.out("a\u001eorch");
        awaitOutput(run, "name? a");
        exec.out("!");
        awaitOutput(run, "name? a\u001eorch!");

        exec.out(marker(0));
        exec.err(marker(0));
        assertThat(run.awaitExit()).isZero();
    }

    @Test
    void aStreamEndingWithoutAMarkerTakesTheServersStatus() throws Exception {
        Run run = startOpen();
        FakeExecServer.Exec exec = server.awaitExec();

        exec.out("out\u001eorchard-exit:");
        exec.err(marker(0));
        exec.exit(9);

        assertThat(run.awaitExit()).isEqualTo(9);
        assertThat(run.stdout.toString()).isEqualTo("out\u001eorchard-exit:");
        assertThat(run.stderr.toString()).isEmpty();
    }

    @Test
    void aBrokenStreamDeliversWhatWasHeldAndReportsTheFailure() throws Exception {
        Run run = startOpen();
        FakeExecServer.Exec exec = server.awaitExec();

        exec.out("out\u001e");
        awaitOutput(run, "out");
        server.client().getHttpClient().dispatcher().cancelAll();

        assertThat(run.awaitExit()).isEqualTo(255);
        assertThat(run.stdout.toString()).isEqualTo("out\u001e");
        assertThat(run.stderr.toString()).startsWith("Pod exec stream failed: ");
    }

    @Test
    void aTtySessionPassesEverythingThrough() throws Exception {
        Run run = startPty(route(), RelayCommand.Mode.EXEC, "top", null, Map.of(Environment.ENV_TERM, "xterm"));
        FakeExecServer.Exec exec = server.awaitExec();
        String output = "\u001eorchard-exit:" + "0".repeat(32) + ":1\u001e\u001e";

        exec.out(output);
        exec.exit(0);

        assertThat(run.awaitExit()).isZero();
        assertThat(run.stdout.toString()).isEqualTo(output);
    }

    /** A command without a PTY, whose client has sent nothing and not closed. */
    private Run startOpen() throws IOException {
        return start(route(), RelayCommand.Mode.EXEC, "true", null, Map.of());
    }

    private String marker(int status) {
        return "\u001eorchard-exit:" + nonce() + ":" + status + "\u001e";
    }

    private static void awaitOutput(Run run, String expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!run.stdout.toString().equals(expected) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(run.stdout.toString()).isEqualTo(expected);
    }

    private PodExecCommand command(GatewayRoute route, RelayCommand.Mode mode, String command) {
        return new PodExecCommand(route, (Pod) route.details(), mode, command,
                pod -> new PodExec(server.client(), pod, KubernetesRetry.DEFAULT));
    }

    /** A null {@code stdin} is a client that has sent nothing and not closed. */
    private Run start(GatewayRoute route, RelayCommand.Mode mode, String command, String stdin,
                      Map<String, String> env) throws IOException {
        return Run.start(command(route, mode, command), stdin == null ? new BlockingInputStream() : bytes(stdin), env);
    }

    /** As {@link #start}, for a client that sent {@code pty-req}. */
    private Run startPty(GatewayRoute route, RelayCommand.Mode mode, String command, String stdin,
                         Map<String, String> env) throws IOException {
        PtyAwareChannelSession channel = mock(PtyAwareChannelSession.class);
        when(channel.ptyRequested()).thenReturn(true);
        return Run.start(command(route, mode, command), stdin == null ? new BlockingInputStream() : bytes(stdin), env,
                channel);
    }

    private void awaitRequest() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (server.execs.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(server.execs).isNotEmpty();
    }

    private static void awaitSize(FakeExecServer.Exec exec, String size) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!exec.sizes.contains(size) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(exec.sizes).contains(size);
    }

    private static InputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private record Run(PodExecCommand command, ChannelSession channel, Environment environment,
                       ByteArrayOutputStream stdout, ByteArrayOutputStream stderr, CompletableFuture<Integer> exit) {

        static Run start(PodExecCommand command, InputStream stdin, Map<String, String> env) throws IOException {
            return start(command, stdin, env, mock(ChannelSession.class));
        }

        static Run start(PodExecCommand command, InputStream stdin, Map<String, String> env, ChannelSession channel)
                throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            CompletableFuture<Integer> exit = new CompletableFuture<>();
            command.setInputStream(stdin);
            command.setOutputStream(out);
            command.setErrorStream(err);
            command.setExitCallback((code, message, closeImmediately) -> exit.complete(code));
            Environment environment = mock(Environment.class);
            when(environment.getEnv()).thenReturn(env);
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
}
