package dev.orchard.vine;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.mockwebserver.MockWebServer;
import io.fabric8.mockwebserver.http.Dispatcher;
import io.fabric8.mockwebserver.http.MockResponse;
import io.fabric8.mockwebserver.http.RecordedRequest;
import io.fabric8.mockwebserver.http.Response;
import io.fabric8.mockwebserver.http.WebSocket;
import io.fabric8.mockwebserver.http.WebSocketListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class PodCommandRunnerTest {

    private static final int STDOUT = 1;
    private static final int STDERR = 2;
    private static final int STATUS = 3;

    private static final String POD = """
        {"apiVersion":"v1","kind":"Pod","metadata":{"name":"grove","namespace":"ns","resourceVersion":"1"},
         "spec":{"containers":[{"name":"dind"}]},
         "status":{"phase":"Running","conditions":[{"type":"Ready","status":"True"}]}}""";

    private final List<String> execPaths = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();
    private Consumer<WebSocket> onOpen = socket -> exit(socket, 0);
    private Consumer<WebSocket> onStdin = socket -> { };
    private int execStatus = 101;

    private MockWebServer server;
    private KubernetesClient client;
    private PodExec exec;
    private PodCommandRunner runner;

    @BeforeEach
    void start() {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return respond(request);
            }
        });
        server.start();
        Config config = new ConfigBuilder(Config.empty())
            .withMasterUrl("http://" + server.getHostName() + ":" + server.getPort())
            .withRequestRetryBackoffLimit(0)
            .build();
        client = new KubernetesClientBuilder().withConfig(config).build();
        exec = new PodExec(client, new PodRef("ns", "grove"));
        runner = new PodCommandRunner(exec);
    }

    @AfterEach
    void stop() {
        client.close();
        server.shutdown();
    }

    private MockResponse respond(RecordedRequest request) {
        String path = request.getPath();
        if (path.contains("/exec?")) {
            execPaths.add(path);
            if (execStatus != 101) {
                return new MockResponse().setResponseCode(execStatus).setBody("forbidden");
            }
            return new MockResponse()
                .setHeader("Sec-WebSocket-Protocol", "v4.channel.k8s.io")
                .withWebSocketUpgrade(new WebSocketListener() {
                    @Override
                    public void onOpen(WebSocket socket, Response response) {
                        onOpen.accept(socket);
                    }

                    @Override
                    public void onMessage(WebSocket socket, byte[] frame) {
                        if (frame.length > 1 && frame[0] == 0) {
                            received.write(frame, 1, frame.length - 1);
                            onStdin.accept(socket);
                        }
                    }

                    @Override
                    public void onClosing(WebSocket socket, int code, String reason) {
                        socket.close(code, reason);
                    }
                });
        }
        String body = path.contains("fieldSelector")
            ? "{\"apiVersion\":\"v1\",\"kind\":\"PodList\",\"metadata\":{\"resourceVersion\":\"1\"},\"items\":[" + POD + "]}"
            : POD;
        return new MockResponse().setResponseCode(200).setBody(body);
    }

    private static void frame(WebSocket socket, int channel, String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        byte[] bytes = new byte[body.length + 1];
        bytes[0] = (byte) channel;
        System.arraycopy(body, 0, bytes, 1, body.length);
        socket.send(bytes);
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
        return List.of("setpriv", "--reuid=orchard", "--regid=orchard", "--init-groups",
            "env", "HOME=/home/orchard", "/bin/sh", "-c", PodCommandRunner.WATCHDOG, "orchard-exec",
            Long.toString(timeoutSeconds), command);
    }

    /** The drop this guards against is intermittent and needs a real cluster, so pin the transport. */
    @Test
    void clientUsesOkHttpNotVertx() {
        assertThat(client.getHttpClient().getClass().getName()).contains("okhttp");
    }

    @Test
    void commandRunsAsOrchardUnderTimeout() throws Exception {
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
}
