package dev.orchard.vine;

import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class PodCommandRunnerTest {

    private static final int STDOUT = 1;
    private static final int STDERR = 2;
    private static final int STATUS = 3;

    private final List<String> execPaths = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();
    private Consumer<WebSocket> onOpen = socket -> exit(socket, 0);
    private Consumer<WebSocket> onStdin = socket -> { };
    private int execStatus = 101;
    private String refusalType = "text/plain";
    private String negotiated = "v5.channel.k8s.io";
    private final List<byte[]> frames = new CopyOnWriteArrayList<>();
    private Consumer<WebSocket> onStdinClosed = socket -> { };

    private int throttled;
    private int throttleCode = 429;

    @TempDir
    Path home;

    private MockWebServer server;
    private ApiClient client;
    private PodExec exec;
    private PodCommandRunner runner;

    @BeforeEach
    void start() throws IOException {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return respond(request);
            }
        });
        server.start();
        client = KubernetesClients.create(Files.writeString(home.resolve("kubeconfig"), """
            apiVersion: v1
            kind: Config
            current-context: c
            contexts: [{name: c, context: {cluster: c, user: u}}]
            clusters: [{name: c, cluster: {server: "http://%s:%d"}}]
            users: [{name: u, user: {}}]
            """.formatted(server.getHostName(), server.getPort())));
        exec = new PodExec(client, new PodRef("ns", "grove"));
        runner = new PodCommandRunner(exec);
    }

    @AfterEach
    void stop() {
        KubernetesClients.close(client);
        server.close();
    }

    private MockResponse respond(RecordedRequest request) {
        execPaths.add(request.getTarget());
        if (execPaths.size() <= throttled) {
            return new MockResponse.Builder().code(throttleCode).build();
        }
        if (execStatus != 101) {
            return new MockResponse.Builder().code(execStatus)
                .addHeader("Content-Type", refusalType).body("forbidden").build();
        }
        return new MockResponse.Builder()
            .webSocketUpgrade(new WebSocketListener() {
                @Override
                public void onOpen(WebSocket socket, Response response) {
                    onOpen.accept(socket);
                }

                @Override
                public void onMessage(WebSocket socket, ByteString message) {
                    byte[] frame = message.toByteArray();
                    frames.add(frame);
                    if (frame.length == 2 && frame[0] == (byte) 255 && frame[1] == 0) {
                        onStdinClosed.accept(socket);
                    }
                    if (frame.length > 1 && frame[0] == 0) {
                        received.write(frame, 1, frame.length - 1);
                        onStdin.accept(socket);
                    }
                }

                @Override
                public void onClosing(WebSocket socket, int code, String reason) {
                    socket.close(1000, null);
                }
            })
            .addHeader("Sec-WebSocket-Protocol", negotiated)
            .build();
    }

    private static void frame(WebSocket socket, int channel, String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        byte[] bytes = new byte[body.length + 1];
        bytes[0] = (byte) channel;
        System.arraycopy(body, 0, bytes, 1, body.length);
        socket.send(ByteString.of(bytes));
    }

    private static void exit(WebSocket socket, int code) {
        frame(socket, STATUS, code == 0
            ? "{\"status\":\"Success\"}"
            : "{\"status\":\"Failure\",\"reason\":\"NonZeroExitCode\",\"details\":{\"causes\":"
                + "[{\"reason\":\"ExitCode\",\"message\":\"" + code + "\"}]}}");
    }

    private List<String> requestedArgv() {
        String query = execPaths.getFirst().substring(execPaths.getFirst().indexOf('?') + 1);
        List<String> argv = new ArrayList<>();
        for (String parameter : query.split("&")) {
            if (parameter.startsWith("command=")) {
                argv.add(URLDecoder.decode(parameter.substring("command=".length()), StandardCharsets.UTF_8));
            }
        }
        return argv;
    }

    private static List<String> wrapped(long timeoutSeconds, String command) {
        return List.of("/bin/sh", "-c", ReflectionTestUtils.getField(PodCommandRunner.class, "WATCHDOG").toString(), "orchard-exec",
            Long.toString(timeoutSeconds), command);
    }

    @Test
    void commandRunsAsThePodsUserUnderTimeout() throws Exception {
        onOpen = socket -> {
            frame(socket, STDOUT, "hi\n");
            exit(socket, 0);
        };

        assertThat(runner.execute("echo hi")).isEqualTo("hi\n");
        assertThat(requestedArgv()).isEqualTo(wrapped(60, "echo hi"));
    }

    @Test
    void stdinIsLengthPrefixedAndNotInArgv() throws Exception {
        onOpen = socket -> { };
        onStdin = socket -> {
            if (received.size() >= 4) {
                exit(socket, 0);
            }
        };

        runner.execute("cat > f", "tok\n".getBytes(StandardCharsets.UTF_8), 10);

        assertThat(requestedArgv()).isEqualTo(wrapped(10,
            "head -c 4 | { /bin/sh -c 'cat > f'; status=$?; cat >/dev/null; exit $status; }"));
        assertThat(String.join(" ", requestedArgv())).doesNotContain("tok");
        assertThat(received.toString(StandardCharsets.UTF_8)).isEqualTo("tok\n");
    }

    @Test
    void nonZeroExitThrowsWithStderr() {
        onOpen = socket -> {
            frame(socket, STDERR, "fatal: x\n");
            exit(socket, 128);
        };

        assertThatThrownBy(() -> runner.execute("git clone"))
            .isInstanceOf(IOException.class)
            .hasMessage("Pod command failed with exit code 128: git clone - fatal: x");
    }

    @Test
    void stderrIsCapped() {
        onOpen = socket -> {
            frame(socket, STDERR, "e".repeat(100_000));
            exit(socket, 1);
        };

        assertThatThrownBy(() -> runner.execute("noisy"))
            .isInstanceOf(IOException.class)
            .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThan(66 * 1024));
    }

    private static final int MEBIBYTE = 1 << 20;

    /** Sends {@code bytes} of output with no newline, no faster than it is taken, then {@code then}. */
    private static void pour(WebSocket socket, int bytes, Runnable then) {
        Thread.ofVirtual().start(() -> {
            for (int sent = 0; sent < bytes; sent += MEBIBYTE) {
                while (socket.queueSize() > 4 * MEBIBYTE) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                frame(socket, STDOUT, "o".repeat(Math.min(MEBIBYTE, bytes - sent)));
            }
            then.run();
        });
    }

    @Test
    void stdoutOfSixteenMebibytesIsReturned() throws Exception {
        onOpen = socket -> pour(socket, 16 * MEBIBYTE, () -> exit(socket, 0));

        assertThat(runner.execute("cat big")).hasSize(16 * MEBIBYTE + 1);
    }

    @Test
    void stdoutBeyondSixteenMebibytesFailsACommandThatSucceeds() {
        onOpen = socket -> pour(socket, 16 * MEBIBYTE + 1, () -> exit(socket, 0));

        assertThatThrownBy(() -> runner.execute("cat big"))
            .isInstanceOf(IOException.class)
            .hasMessage("Pod command wrote more than 16 MiB to standard output: cat big");
    }

    /** As {@code cat} of a link to {@code /dev/zero}: the command is given up on, not waited for. */
    @Test
    @Timeout(20)
    void stdoutThatDoesNotEndFailsTheCommandAtTheLimit() {
        onOpen = socket -> pour(socket, 24 * MEBIBYTE, () -> { });

        assertThatThrownBy(() -> runner.execute("cat zero", 600))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("more than 16 MiB");
        assertThat(runner.readFile("zero")).isEmpty();
    }

    /** A build says why it failed last. */
    @Test
    void theEndOfALongStderrIsKept() {
        onOpen = socket -> {
            frame(socket, STDERR, "first line\n" + ("progress\n").repeat(30_000) + "the actual error\n");
            exit(socket, 1);
        };

        assertThatThrownBy(() -> runner.execute("build"))
            .isInstanceOf(IOException.class)
            .hasMessageEndingWith("progress\nthe actual error")
            .hasMessageNotContaining("first line")
            .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThan(66 * 1024));
    }

    /** BusyBox's timeout ends with the signal it sent. */
    @Test
    void terminationAfterTheLimitIsReportedAsTimeout() {
        onOpen = socket -> CompletableFuture.delayedExecutor(1100, TimeUnit.MILLISECONDS)
            .execute(() -> exit(socket, 143));

        assertThatThrownBy(() -> runner.execute("sleep 99", 1))
            .hasMessageContaining("timed out after 1s");
    }

    @Test
    void terminationBeforeTheLimitKeepsItsExitCode() {
        onOpen = socket -> exit(socket, 143);

        assertThatThrownBy(() -> runner.execute("stopped", 60))
            .hasMessageContaining("exit code 143");
    }

    @Test
    void timeoutExitIsReportedAsTimeout() {
        onOpen = socket -> exit(socket, 124);

        assertThatThrownBy(() -> runner.execute("sleep 99", 5))
            .isInstanceOf(IOException.class)
            .hasMessage("Pod command timed out after 5s: sleep 99");
    }

    @Test
    void killAfterTheLimitIsReportedAsTimeout() {
        onOpen = socket -> CompletableFuture.delayedExecutor(1100, TimeUnit.MILLISECONDS)
            .execute(() -> exit(socket, 137));

        assertThatThrownBy(() -> runner.execute("trap '' TERM; sleep 99", 1))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("timed out after 1s");
    }

    @Test
    void killBeforeTheLimitKeepsItsExitCode() {
        onOpen = socket -> exit(socket, 137);

        assertThatThrownBy(() -> runner.execute("hungry", 60))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("exit code 137");
    }

    @Test
    void timeoutThatIsNotPositiveIsRejected() {
        for (long timeoutSeconds : new long[] {0, -1}) {
            assertThatThrownBy(() -> runner.execute("true", timeoutSeconds))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> runner.executeStreaming("true", line -> { }, timeoutSeconds))
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(execPaths).isEmpty();
    }

    @Test
    void silentServerIsReportedAsTimeout() {
        onOpen = socket -> { };

        assertThatThrownBy(() -> runner.execute("sleep 99", 1))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("timed out after 1s");
    }

    @Test
    void streamingDeliversLinesInOrder() throws Exception {
        onOpen = socket -> {
            frame(socket, STDOUT, "one\ntw");
            frame(socket, STDOUT, "o\nthree");
            exit(socket, 0);
        };
        List<String> lines = new CopyOnWriteArrayList<>();

        runner.executeStreaming("build", lines::add, 10);

        assertThat(lines).containsExactly("one", "two", "three");
    }

    @Test
    void streamingNonZeroExitDeliversOutputAndThrows() {
        onOpen = socket -> {
            frame(socket, STDOUT, "step 1\n");
            frame(socket, STDERR, "boom\n");
            exit(socket, 2);
        };
        List<String> lines = new CopyOnWriteArrayList<>();

        assertThatThrownBy(() -> runner.executeStreaming("build", lines::add, 10))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("exit code 2")
            .hasMessageContaining("boom");
        assertThat(lines).containsExactly("step 1");
    }

    @Test
    void failingLineConsumerFailsTheStream() {
        onOpen = socket -> frame(socket, STDOUT, "one\n");
        IllegalStateException broken = new IllegalStateException("broken");

        assertThatThrownBy(() -> runner.executeStreaming("build", line -> {
            throw broken;
        }, 20))
            .isInstanceOf(IOException.class)
            .hasMessage("Streaming line consumer failed")
            .hasCause(broken);
    }

    @Test
    void readFileReturnsContentOrEmpty() {
        onOpen = socket -> {
            frame(socket, STDOUT, "content\n");
            exit(socket, 0);
        };
        assertThat(runner.readFile("/a b")).contains("content\n");
        assertThat(requestedArgv()).isEqualTo(wrapped(60, "cat '/a b' 2>/dev/null"));

        onOpen = socket -> exit(socket, 1);
        assertThat(runner.readFile("/missing")).isEmpty();
    }

    @Test
    void rejectedExecThrowsIOException() {
        execStatus = 403;

        assertThatThrownBy(() -> exec.open(List.of("true"), false, false))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("ns/grove");
    }

    @Test
    void statusWithoutExitCodeFailsExitCode() throws Exception {
        onOpen = socket -> frame(socket, STATUS,
            "{\"status\":\"Failure\",\"reason\":\"InternalError\",\"message\":\"executable not found\"}");

        try (PodExec.Session session = exec.open(List.of("nope"), false, false)) {
            assertThatThrownBy(() -> session.exitCode().get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IOException.class)
                .hasMessageContaining("executable not found");
        }
    }

    @Test
    void streamDroppedBeforeStatusFailsExitCode() throws Exception {
        onOpen = socket -> {
            frame(socket, STDOUT, "partial");
            socket.close(1011, "gone");
        };

        try (PodExec.Session session = exec.open(List.of("true"), false, false)) {
            assertThat(session.stdout().readAllBytes()).asString(StandardCharsets.UTF_8).isEqualTo("partial");
            assertThatThrownBy(() -> session.exitCode().get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IOException.class);
        }
    }

    @Test
    void closeBeforeStatusFailsExitCode() throws Exception {
        onOpen = socket -> { };
        PodExec.Session session = exec.open(List.of("sleep", "99"), true, true);

        session.close();

        assertThat(session.exitCode()).isCompletedExceptionally();
        assertThatThrownBy(() -> session.exitCode().get())
            .hasCauseInstanceOf(IOException.class);
    }

    @Test
    void nonZeroExitEndsStdoutNormally() throws Exception {
        onOpen = socket -> {
            frame(socket, STDOUT, "out");
            exit(socket, 3);
        };

        try (PodExec.Session session = exec.open(List.of("false"), false, false)) {
            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isEqualTo(3);
            assertThat(session.stdout().readAllBytes()).asString(StandardCharsets.UTF_8).isEqualTo("out");
        }
    }

    @Test
    void closingStdinTellsTheServer() throws Exception {
        onOpen = socket -> { };
        onStdinClosed = socket -> {
            frame(socket, STDOUT, received.toString(StandardCharsets.UTF_8));
            exit(socket, 0);
        };

        try (PodExec.Session session = exec.open(List.of("cat"), true, false)) {
            session.stdin().write('x');
            session.stdin().close();
            session.stdin().close();

            assertThat(session.stdout().readAllBytes()).asString(StandardCharsets.UTF_8).isEqualTo("x");
            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isZero();
            assertThatThrownBy(() -> session.stdin().write('y'))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("closed");
        }
        assertThat(frames).filteredOn(frame -> frame[0] == (byte) 255).hasSize(1);
    }

    @Test
    void writingAfterTheProcessExitedFails() throws Exception {
        try (PodExec.Session session = exec.open(List.of("true"), true, false)) {
            session.exitCode().get(10, TimeUnit.SECONDS);

            assertThatThrownBy(() -> session.stdin().write('y')).isInstanceOf(IOException.class);
        }
    }

    @Test
    void largeStdinArrivesInBoundedFrames() throws Exception {
        byte[] input = "0123456789".repeat(20_000).getBytes(StandardCharsets.UTF_8);
        onOpen = socket -> { };
        onStdinClosed = socket -> exit(socket, 0);

        try (PodExec.Session session = exec.open(List.of("cat"), true, false)) {
            session.stdin().write(input);
            session.stdin().close();
            session.exitCode().get(10, TimeUnit.SECONDS);
        }

        assertThat(received.toByteArray()).isEqualTo(input);
        assertThat(frames).allSatisfy(frame -> assertThat(frame.length).isLessThanOrEqualTo(32 * 1024 + 1));
    }

    @Test
    void resizeIsSentOnTheResizeChannel() throws Exception {
        onOpen = socket -> { };

        try (PodExec.Session session = exec.open(List.of("sh"), true, true)) {
            session.resize(132, 43);
            long deadline = System.currentTimeMillis() + 5_000;
            while (frames.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
        }

        assertThat(frames.getFirst()[0]).isEqualTo((byte) 4);
        assertThat(new String(frames.getFirst(), 1, frames.getFirst().length - 1, StandardCharsets.UTF_8))
            .isEqualTo("{\"Width\":132,\"Height\":43}");
    }

    @Test
    void unreadOutputHoldsBackTheStatusUntilItIsRead() throws Exception {
        onOpen = socket -> {
            for (int i = 0; i < 8; i++) {
                frame(socket, STDOUT, "o".repeat(16 * 1024));
            }
            exit(socket, 0);
        };

        try (PodExec.Session session = exec.open(List.of("yes"), false, false)) {
            assertThatThrownBy(() -> session.exitCode().get(500, TimeUnit.MILLISECONDS))
                .isInstanceOf(TimeoutException.class);
            assertThat(session.stdout().readAllBytes()).hasSize(8 * 16 * 1024);
            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isZero();
        }
    }

    @Test
    void closedOutputStreamIsDiscardedRatherThanStalling() throws Exception {
        onOpen = socket -> {
            for (int i = 0; i < 8; i++) {
                frame(socket, STDOUT, "o".repeat(16 * 1024));
            }
            exit(socket, 0);
        };

        try (PodExec.Session session = exec.open(List.of("yes"), false, false)) {
            // closing matters only once the stream is holding the connection back
            assertThatThrownBy(() -> session.exitCode().get(500, TimeUnit.MILLISECONDS))
                .isInstanceOf(TimeoutException.class);
            session.stdout().close();

            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isZero();
        }
    }

    @Test
    void serverThatDoesNotNegotiateV5IsRefused() {
        negotiated = "v4.channel.k8s.io";

        assertThatThrownBy(() -> exec.open(List.of("true"), true, false))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("ns/grove")
            .hasMessageContaining("v5.channel.k8s.io")
            .hasMessageContaining("v4.channel.k8s.io");
    }

    @Test
    void apiRefusalCarriesItsStatusCode() {
        execStatus = 403;
        refusalType = "application/json";

        assertThatThrownBy(() -> exec.open(List.of("true"), false, false))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("ns/grove")
            .cause()
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(403));
    }

    /** What an API server answers when it does not serve the requested subprotocol. */
    @Test
    void bareForbiddenIsReportedAsAnUnservedProtocol() {
        execStatus = 403;

        assertThatThrownBy(() -> exec.open(List.of("true"), false, false))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("v5.channel.k8s.io")
            .hasNoCause();
    }
    @Test
    void aPausedReaderGetsEveryByte() throws Exception {
        int frames = 64;
        onOpen = socket -> {
            for (int i = 0; i < frames; i++) {
                frame(socket, STDOUT, Integer.toString(i % 10).repeat(128 * 1024));
            }
            exit(socket, 0);
        };

        try (PodExec.Session session = exec.open(List.of("yes"), false, false)) {
            byte[] start = session.stdout().readNBytes(1000);
            Thread.sleep(1500);
            byte[] rest = session.stdout().readAllBytes();

            assertThat(start.length + rest.length).isEqualTo(frames * 128 * 1024);
            assertThat(rest[rest.length - 1]).isEqualTo((byte) ('0' + (frames - 1) % 10));
            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isZero();
        }
    }

    /** A reading thread that ends must not take the output that follows with it. */
    @Test
    void outputSurvivesAChangeOfReadingThread() throws Exception {
        CompletableFuture<Void> firstReaderGone = new CompletableFuture<>();
        onOpen = socket -> {
            frame(socket, STDOUT, "first");
            firstReaderGone.thenRun(() -> {
                frame(socket, STDOUT, "second");
                exit(socket, 0);
            });
        };

        try (PodExec.Session session = exec.open(List.of("yes"), false, false)) {
            Thread first = Thread.ofPlatform().start(() -> {
                try {
                    session.stdout().readNBytes(5);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            first.join();
            firstReaderGone.complete(null);

            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isZero();
            assertThat(session.stdout().readAllBytes()).asString(StandardCharsets.UTF_8).isEqualTo("second");
        }
    }

    /**
     * The server stops reading for longer than the ten seconds the client's own stream waits for
     * room, with more input than the transport will queue.
     */
    @Test
    void aWriterIsHeldBackWhileTheServerIsNotReading() throws Exception {
        byte[] input = new byte[48 * 1024 * 1024];
        CountDownLatch reading = new CountDownLatch(1);
        onOpen = socket -> { };
        onStdin = socket -> {
            try {
                reading.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        onStdinClosed = socket -> exit(socket, 0);

        try (PodExec.Session session = exec.open(List.of("cat"), true, false)) {
            CompletableFuture<Void> written = CompletableFuture.runAsync(() -> {
                try {
                    session.stdin().write(input);
                    session.stdin().close();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, task -> Thread.ofVirtual().start(task));

            assertThatThrownBy(() -> written.get(12, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
            reading.countDown();

            written.get(30, TimeUnit.SECONDS);
            assertThat(session.exitCode().get(30, TimeUnit.SECONDS)).isZero();
        }
        assertThat(received.size()).isEqualTo(input.length);
    }

    /** The read timeout bounds REST calls, not a session that is merely quiet. */
    @Test
    void aSessionQuietForLongerThanTheReadTimeoutSurvives() throws Exception {
        client.setHttpClient(client.getHttpClient().newBuilder().readTimeout(Duration.ofMillis(300)).build());
        onOpen = socket -> CompletableFuture.delayedExecutor(1200, TimeUnit.MILLISECONDS)
            .execute(() -> exit(socket, 0));

        try (PodExec.Session session = exec.open(List.of("sleep", "1"), false, false)) {
            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isZero();
        }
    }

    @Test
    void closingASessionWithUnsentInputDoesNotWait() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        onOpen = socket -> { };
        onStdin = socket -> {
            try {
                done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        PodExec.Session session = exec.open(List.of("cat"), true, false);
        Thread writer = Thread.ofVirtual().start(() -> {
            try {
                session.stdin().write(new byte[48 * 1024 * 1024]);
            } catch (IOException e) {
                // expected once the session is closed
            }
        });
        Thread.sleep(1000);

        long started = System.nanoTime();
        session.close();

        assertThat(System.nanoTime() - started).isLessThan(TimeUnit.SECONDS.toNanos(2));
        done.countDown();
        writer.join(10_000);
        assertThat(writer.isAlive()).isFalse();
    }

    /** The transport runs five requests to one host at a time unless told otherwise. */
    @Test
    void manySessionsCanBeHeldOpenAtOnce() throws Exception {
        onOpen = socket -> { };
        List<PodExec.Session> open = new ArrayList<>();
        try {
            for (int i = 0; i < 70; i++) {
                open.add(exec.open(List.of("sleep", "99"), false, false));
            }
            assertThat(open).hasSize(70);
        } finally {
            open.forEach(PodExec.Session::close);
        }
    }

    @Test
    void aThrottledExecIsRetried() throws Exception {
        throttled = 2;

        try (PodExec.Session session = exec.open(List.of("true"), false, false)) {
            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isZero();
        }
        assertThat(execPaths).hasSize(3);
    }

    @Test
    void anExecIsNotRepeatedAfterAServerError() {
        throttled = 1;
        throttleCode = 503;

        assertThatThrownBy(() -> exec.open(List.of("true"), false, false))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("503");
        assertThat(execPaths).hasSize(1);
    }

    /** Holds the server's reading thread, so that it takes no more input and answers no close. */
    private static void stopReading(CountDownLatch until) {
        try {
            until.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Thread flood(PodExec.Session session) {
        return Thread.ofVirtual().start(() -> {
            try {
                session.stdin().write(new byte[48 * 1024 * 1024]);
            } catch (IOException e) {
                // the session ended
            }
        });
    }

    private void awaitNoConnection() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (client.getHttpClient().dispatcher().runningCallsCount() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(client.getHttpClient().dispatcher().runningCallsCount()).as("open connections").isZero();
    }

    @Test
    void closingDropsTheConnectionOfAServerThatStoppedReading() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        onOpen = socket -> { };
        onStdin = socket -> stopReading(done);
        try (PodExec.Session session = exec.open(List.of("cat"), true, false)) {
            Thread writer = flood(session);
            Thread.sleep(1000);

            session.close();

            awaitNoConnection();
            writer.join(5_000);
        } finally {
            done.countDown();
        }
    }

    @Test
    void anExitStatusDropsTheConnectionOfAServerThatStoppedReading() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        CountDownLatch flooded = new CountDownLatch(1);
        onOpen = socket -> { };
        onStdin = socket -> {
            stopReading(flooded);
            exit(socket, 0);
            stopReading(done);
        };
        try (PodExec.Session session = exec.open(List.of("cat"), true, false)) {
            flood(session);
            Thread.sleep(1000);
            flooded.countDown();

            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isZero();
            awaitNoConnection();
        } finally {
            flooded.countDown();
            done.countDown();
        }
    }

    @Test
    void aServerCloseEndsTheSessionOfAServerThatStoppedReading() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        CountDownLatch flooded = new CountDownLatch(1);
        onOpen = socket -> { };
        onStdin = socket -> {
            stopReading(flooded);
            socket.close(1000, "enough");
            stopReading(done);
        };
        try (PodExec.Session session = exec.open(List.of("cat"), true, false)) {
            flood(session);
            Thread.sleep(1000);
            flooded.countDown();

            // the session learns of the close only once the blocked write is cut short
            assertThatThrownBy(() -> session.exitCode().get(15, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IOException.class);
        } finally {
            flooded.countDown();
            done.countDown();
        }
    }

    /** The connection is dropped a while after the status; what came before it must not be. */
    @Test
    void aSlowReaderKeepsItsOutputAfterTheConnectionIsDropped() throws Exception {
        onOpen = socket -> {
            frame(socket, STDOUT, "a".repeat(16 * 1024));
            frame(socket, STDOUT, "b".repeat(8 * 1024));
            exit(socket, 0);
        };

        try (PodExec.Session session = exec.open(List.of("yes"), false, false)) {
            assertThat(session.exitCode().get(10, TimeUnit.SECONDS)).isZero();
            Thread.sleep(12_000);

            assertThat(session.stdout().readAllBytes()).hasSize(24 * 1024);
        }
    }

}
