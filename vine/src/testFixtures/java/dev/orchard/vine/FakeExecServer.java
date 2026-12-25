package dev.orchard.vine;

import io.kubernetes.client.openapi.ApiClient;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.function.Function;

/** A Kubernetes API server's pod exec, over {@code v5.channel.k8s.io}. */
public final class FakeExecServer implements AutoCloseable {

    private static final int STDIN = 0;
    private static final int STDOUT = 1;
    private static final int STDERR = 2;
    private static final int STATUS = 3;
    private static final int RESIZE = 4;
    private static final int CLOSE_STREAM = 255;

    /** One exec request, and the server's end of its connection. */
    public static final class Exec {
        /** The pod's path, such as {@code /api/v1/namespaces/groves/pods/grove-1/exec}. */
        public final String path;
        public final List<String> argv = new ArrayList<>();
        public final boolean stdin;
        public final boolean tty;
        public final ByteArrayOutputStream received = new ByteArrayOutputStream();
        /** Every message the client sent, its channel byte first. */
        public final List<byte[]> frames = new CopyOnWriteArrayList<>();
        public final CountDownLatch stdinClosed = new CountDownLatch(1);
        /** Counted down once the client has closed or dropped the connection. */
        public final CountDownLatch closed = new CountDownLatch(1);
        public final List<String> sizes = new CopyOnWriteArrayList<>();
        private final CompletableFuture<WebSocket> socket = new CompletableFuture<>();

        private Exec(String target) {
            int query = target.indexOf('?');
            path = target.substring(0, query);
            boolean hasStdin = false;
            boolean hasTty = false;
            for (String parameter : target.substring(query + 1).split("&")) {
                if (parameter.startsWith("command=")) {
                    argv.add(URLDecoder.decode(parameter.substring("command=".length()), StandardCharsets.UTF_8));
                }
                hasStdin |= parameter.equals("stdin=true");
                hasTty |= parameter.equals("tty=true");
            }
            stdin = hasStdin;
            tty = hasTty;
        }

        public void out(String text) {
            out(text.getBytes(StandardCharsets.UTF_8));
        }

        public void out(byte[] bytes) {
            send(STDOUT, bytes);
        }

        public void err(String text) {
            send(STDERR, text.getBytes(StandardCharsets.UTF_8));
        }

        public void exit(int code) {
            status(code == 0 ? "{\"status\":\"Success\"}"
                    : "{\"status\":\"Failure\",\"reason\":\"NonZeroExitCode\",\"details\":{\"causes\":"
                        + "[{\"reason\":\"ExitCode\",\"message\":\"" + code + "\"}]}}");
        }

        /** Sends {@code json} as the exec's status. */
        public void status(String json) {
            send(STATUS, json.getBytes(StandardCharsets.UTF_8));
        }

        /** Closes the connection without a status. */
        public void hangUp() {
            close(1011, "gone");
        }

        public void close(int code, String reason) {
            socket().close(code, reason);
        }

        /** The bytes sent but not yet on the wire. */
        public long queueSize() {
            return socket().queueSize();
        }

        private void send(int channel, byte[] body) {
            byte[] frame = new byte[body.length + 1];
            frame[0] = (byte) channel;
            System.arraycopy(body, 0, frame, 1, body.length);
            socket().send(ByteString.of(frame));
        }

        private WebSocket socket() {
            try {
                return socket.get(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } catch (ExecutionException | TimeoutException e) {
                throw new IllegalStateException("The exec was never connected", e);
            }
        }
    }

    public final List<Exec> execs = new CopyOnWriteArrayList<>();
    /** What the server does once an exec is connected. */
    public volatile Consumer<Exec> onOpen = exec -> { };
    /** What the server does on each message of standard input, on the connection's reading thread. */
    public volatile Consumer<Exec> onStdin = exec -> { };
    /** What the server does once the client has closed standard input. */
    public volatile Consumer<Exec> onStdinClosed = exec -> { };
    /** The subprotocol the upgrade answers with. */
    public volatile String protocol = "v5.channel.k8s.io";
    /** Anything but 101 refuses the upgrade with that status. */
    public volatile int status = 101;
    /** The upgrade is answered once this is counted down. */
    public volatile CountDownLatch answer = new CountDownLatch(0);

    private final MockWebServer server = new MockWebServer();
    private ApiClient client;

    /** Not yet serving: see {@link #start}. */
    public FakeExecServer() {
    }

    /** Starts serving execs, with a {@link #client} whose pings are off. */
    public FakeExecServer(Path directory) throws IOException {
        start(this::exec);
        client = KubernetesClients.create(kubeconfig(directory), Duration.ZERO);
    }

    /** Starts serving; {@code dispatch} answers each request, with {@link #exec} for one that is an exec. */
    public void start(Function<RecordedRequest, MockResponse> dispatch) throws IOException {
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return dispatch.apply(request);
            }
        });
        server.start();
    }

    /** Writes a kubeconfig for this server into {@code directory}. */
    public Path kubeconfig(Path directory) throws IOException {
        return Files.writeString(directory.resolve("kubeconfig"), """
                apiVersion: v1
                kind: Config
                current-context: c
                contexts: [{name: c, context: {cluster: c, user: u}}]
                clusters: [{name: c, cluster: {server: "http://%s:%d"}}]
                users: [{name: u, user: {}}]
                """.formatted(server.getHostName(), server.getPort()));
    }

    public ApiClient client() {
        return client;
    }

    /** The exec requested last, once the server has connected it. */
    public Exec awaitExec() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (execs.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        Exec exec = execs.getLast();
        exec.socket();
        return exec;
    }

    public MockResponse exec(RecordedRequest request) {
        Exec exec = new Exec(request.getTarget());
        execs.add(exec);
        try {
            answer.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (status != 101) {
            return new MockResponse.Builder().code(status)
                    .addHeader("Content-Type", "text/plain").body("refused").build();
        }
        return new MockResponse.Builder()
                .webSocketUpgrade(new WebSocketListener() {
                    @Override
                    public void onOpen(WebSocket socket, Response response) {
                        exec.socket.complete(socket);
                        onOpen.accept(exec);
                    }

                    @Override
                    public void onMessage(WebSocket socket, ByteString message) {
                        take(exec, message.toByteArray());
                    }

                    @Override
                    public void onClosing(WebSocket socket, int code, String reason) {
                        exec.closed.countDown();
                        socket.close(1000, null);
                    }

                    @Override
                    public void onFailure(WebSocket socket, Throwable failure, Response response) {
                        exec.closed.countDown();
                    }
                })
                .addHeader("Sec-WebSocket-Protocol", protocol)
                .build();
    }

    private void take(Exec exec, byte[] frame) {
        exec.frames.add(frame);
        int channel = frame[0] & 0xFF;
        if (channel == STDIN && frame.length > 1) {
            exec.received.write(frame, 1, frame.length - 1);
            onStdin.accept(exec);
        } else if (channel == RESIZE) {
            exec.sizes.add(new String(frame, 1, frame.length - 1, StandardCharsets.UTF_8));
        } else if (channel == CLOSE_STREAM && frame.length == 2 && frame[1] == STDIN) {
            exec.stdinClosed.countDown();
            onStdinClosed.accept(exec);
        }
    }

    @Override
    public void close() {
        if (client != null) {
            KubernetesClients.close(client);
        }
        server.close();
    }
}
