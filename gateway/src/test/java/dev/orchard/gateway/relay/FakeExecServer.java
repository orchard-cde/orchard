package dev.orchard.gateway.relay;

import dev.orchard.vine.KubernetesClients;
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

/** A Kubernetes API server that serves only pod exec, over {@code v5.channel.k8s.io}. */
final class FakeExecServer implements AutoCloseable {

    private static final int STDIN = 0;
    private static final int STDOUT = 1;
    private static final int STDERR = 2;
    private static final int STATUS = 3;
    private static final int RESIZE = 4;
    private static final int CLOSE_STREAM = 255;

    /** One exec request, and the server's end of its connection. */
    static final class Exec {
        /** The pod's path, such as {@code /api/v1/namespaces/groves/pods/grove-1/exec}. */
        final String path;
        final List<String> argv = new ArrayList<>();
        final boolean stdin;
        final boolean tty;
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final CountDownLatch stdinClosed = new CountDownLatch(1);
        /** Counted down once the client has closed or dropped the connection. */
        final CountDownLatch closed = new CountDownLatch(1);
        final List<String> sizes = new CopyOnWriteArrayList<>();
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

        void out(String text) {
            out(text.getBytes(StandardCharsets.UTF_8));
        }

        void out(byte[] bytes) {
            send(STDOUT, bytes);
        }

        void err(String text) {
            send(STDERR, text.getBytes(StandardCharsets.UTF_8));
        }

        void exit(int code) {
            send(STATUS, (code == 0 ? "{\"status\":\"Success\"}"
                    : "{\"status\":\"Failure\",\"reason\":\"NonZeroExitCode\",\"details\":{\"causes\":"
                        + "[{\"reason\":\"ExitCode\",\"message\":\"" + code + "\"}]}}")
                    .getBytes(StandardCharsets.UTF_8));
        }

        /** Closes the connection without a status. */
        void hangUp() {
            socket().close(1011, "gone");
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

        private void take(byte[] frame) {
            int channel = frame[0] & 0xFF;
            if (channel == STDIN) {
                received.write(frame, 1, frame.length - 1);
            } else if (channel == RESIZE) {
                sizes.add(new String(frame, 1, frame.length - 1, StandardCharsets.UTF_8));
            } else if (channel == CLOSE_STREAM && frame.length == 2 && frame[1] == STDIN) {
                stdinClosed.countDown();
            }
        }
    }

    final List<Exec> execs = new CopyOnWriteArrayList<>();
    /** What the server does once an exec is connected. */
    volatile Consumer<Exec> onOpen = exec -> { };
    /** Anything but 101 refuses the upgrade with that status. */
    volatile int status = 101;
    /** The upgrade is answered once this is counted down. */
    volatile CountDownLatch answer = new CountDownLatch(0);

    private final MockWebServer server = new MockWebServer();
    private final ApiClient client;

    FakeExecServer(Path directory) throws IOException {
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return respond(request);
            }
        });
        server.start();
        client = KubernetesClients.create(Files.writeString(directory.resolve("kubeconfig"), """
                apiVersion: v1
                kind: Config
                current-context: c
                contexts: [{name: c, context: {cluster: c, user: u}}]
                clusters: [{name: c, cluster: {server: "http://%s:%d"}}]
                users: [{name: u, user: {}}]
                """.formatted(server.getHostName(), server.getPort())), Duration.ZERO);
    }

    ApiClient client() {
        return client;
    }

    /** The exec requested last, once the server has connected it. */
    Exec awaitExec() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (execs.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        Exec exec = execs.getLast();
        exec.socket();
        return exec;
    }

    private MockResponse respond(RecordedRequest request) {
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
                        exec.take(message.toByteArray());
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
                .addHeader("Sec-WebSocket-Protocol", "v5.channel.k8s.io")
                .build();
    }

    @Override
    public void close() {
        KubernetesClients.close(client);
        server.close();
    }
}
