package dev.orchard.vine;

import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.JSON;
import io.kubernetes.client.openapi.Pair;
import io.kubernetes.client.openapi.models.V1Status;
import io.kubernetes.client.openapi.models.V1StatusCause;
import io.kubernetes.client.util.WebSocketStreamHandler;
import io.kubernetes.client.util.WebSockets;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Starts processes in one pod over the Kubernetes exec API.
 *
 * <p>The protocol, {@code v5.channel.k8s.io} (the first that can close a process's standard input),
 * is the official client's {@link WebSocketStreamHandler}. Its {@code Exec} is not used: it returns
 * before the server has answered, so it reports neither a refusal nor an older protocol, and it
 * buffers output in pipes that drop it once the reading thread has ended.
 */
public final class PodExec {

    private static final String PROTOCOL = "v5.channel.k8s.io";
    /** How long a close may take before the connection is cut. */
    private static final Duration CLOSE_GRACE = Duration.ofSeconds(10);

    private final ApiClient client;
    private final PodRef pod;

    public PodExec(ApiClient client, PodRef pod) {
        this.client = client;
        this.pod = pod;
    }

    /**
     * One running exec. {@code stdout} and {@code stderr} must both be read while the process runs:
     * they share a connection, so an unread stream eventually stalls the other and the exit status.
     * The status is also held back while much of the written input is left unread by an exited
     * process. While a stream is full, the server's pongs go unread too: a client with a WebSocket
     * ping interval fails the session after one to two intervals of that.
     */
    public interface Session extends AutoCloseable {

        /**
         * The process's standard input. Writes are sent at once and block while the server is slow to
         * take them; they fail once the session has ended. Closing it ends the process's input,
         * except under a tty, where it has no effect on the process. Discards everything if the
         * session was opened without stdin.
         */
        OutputStream stdin();

        InputStream stdout();

        /** Empty under a tty, which merges stderr into stdout. */
        InputStream stderr();

        /**
         * Completes normally only with a status reported by the server; an API error, a stream
         * failure or a close before that completes it with an {@link IOException}.
         */
        CompletableFuture<Integer> exitCode();

        void resize(int columns, int rows);

        /** Drops the connection. The process in the pod is not guaranteed to stop. */
        @Override
        void close();
    }

    /**
     * Starts {@code argv} in the pod's default container. The arguments are sent in the request URL,
     * so secrets belong on stdin.
     *
     * @throws IOException if the exec cannot start. A refusal by the API server has a
     *     {@link ApiException} with its status code as the cause.
     */
    public Session open(List<String> argv, boolean stdin, boolean tty) throws IOException {
        // Never repeatable: an exec starts a process. A throttled one was not acted on.
        return KubernetesRetry.send(() -> attempt(argv, stdin, tty), false);
    }

    private Session attempt(List<String> argv, boolean stdin, boolean tty) throws IOException {
        ExecSession session = new ExecSession(stdin, tty);
        WebSocket socket;
        try {
            // No write timeout: a process that reads its input slowly holds a write for as long as it likes.
            socket = client.getHttpClient().newBuilder().writeTimeout(Duration.ZERO).build()
                .newWebSocket(request(argv, stdin, tty), session.listener());
        } catch (ApiException | RuntimeException e) {
            throw couldNotStart(e.getMessage(), e);
        }
        String protocol;
        try {
            long timeoutMs = client.getConnectTimeout();
            protocol = timeoutMs > 0 ? session.negotiated.get(timeoutMs, TimeUnit.MILLISECONDS)
                : session.negotiated.get();
        } catch (InterruptedException e) {
            socket.cancel();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while starting a pod exec");
        } catch (ExecutionException e) {
            throw refused(e.getCause());
        } catch (TimeoutException e) {
            socket.cancel();
            throw couldNotStart("the server did not answer in time", e);
        }
        if (!PROTOCOL.equals(protocol)) {
            session.close();
            throw couldNotStart("the server did not negotiate " + PROTOCOL + " (it answered "
                + ("missing".equals(protocol) ? "with no protocol" : protocol) + ")", null);
        }
        return session;
    }

    private Request request(List<String> argv, boolean stdin, boolean tty) throws ApiException {
        List<Pair> query = new ArrayList<>();
        argv.forEach(argument -> query.add(new Pair("command", argument)));
        if (stdin) {
            query.add(new Pair("stdin", "true"));
        }
        query.add(new Pair("stdout", "true"));
        query.add(new Pair(tty ? "tty" : "stderr", "true"));
        return client.buildRequest(client.getBasePath(),
            "/api/v1/namespaces/" + pod.namespace() + "/pods/" + pod.name() + "/exec", "GET", query,
            new ArrayList<>(), null, new HashMap<>(Map.of(WebSockets.STREAM_PROTOCOL_HEADER, PROTOCOL)),
            new HashMap<>(), new HashMap<>(), new String[] {"BearerToken"}, null);
    }

    /** An HTTP answer to the upgrade request other than the upgrade itself. */
    private static final class Refusal extends Exception {

        private final int code;
        private final String contentType;
        private final String retryAfter;

        Refusal(int code, String contentType, String retryAfter) {
            this.code = code;
            this.contentType = contentType;
            this.retryAfter = retryAfter;
        }
    }

    private IOException refused(Throwable failure) {
        if (!(failure instanceof Refusal refusal)) {
            return couldNotStart(failure.getMessage(), failure);
        }
        // An API server refuses a subprotocol it does not serve with a bare 403; its own refusals,
        // RBAC's among them, carry a JSON Status.
        if (refusal.code == 403 && (refusal.contentType == null || !refusal.contentType.contains("json"))) {
            return couldNotStart("HTTP 403 with no API status: the server does not serve " + PROTOCOL
                + ", or something in front of it refused the upgrade", null);
        }
        String message = "pods/exec in " + pod.namespace() + "/" + pod.name() + " was refused with HTTP "
            + refusal.code;
        Map<String, List<String>> headers = refusal.retryAfter == null
            ? Map.of() : Map.of("Retry-After", List.of(refusal.retryAfter));
        return couldNotStart("HTTP " + refusal.code, new ApiException(refusal.code, message, headers, null));
    }

    private IOException couldNotStart(String reason, Throwable cause) {
        return new IOException("Pod exec could not start in " + pod.namespace() + "/" + pod.name()
            + ": " + reason, cause);
    }

    /**
     * One exec. The client's handler frames what is sent; received output goes to
     * {@link ChannelStream}s here rather than to the handler's pipes.
     */
    private static final class ExecSession implements Session {

        private static final int STDIN = 0;
        private static final int STDOUT = 1;
        private static final int STDERR = 2;
        private static final int STATUS = 3;
        private static final int RESIZE = 4;

        private static final String CLOSED_EARLY = "Pod exec closed before reporting an exit status";
        private static final int FRAME_BYTES = 32 * 1024;
        /**
         * The client's stream waits only ten seconds for room, and the transport drops the connection
         * when 16 MiB is queued unsent, so writers are held here, well short of that.
         */
        private static final long SEND_QUEUE_BYTES = 1024 * 1024;

        private final CompletableFuture<String> negotiated = new CompletableFuture<>();
        private final CompletableFuture<Integer> exitCode = new CompletableFuture<>();
        private final OutputStream stdin;
        private final ChannelStream stdout = new ChannelStream();
        private final ChannelStream stderr;
        private final Handler handler = new Handler();
        private volatile WebSocket socket;

        ExecSession(boolean withStdin, boolean tty) {
            this.stdin = withStdin ? new Stdin() : OutputStream.nullOutputStream();
            this.stderr = tty ? null : new ChannelStream();
        }

        /** The client's adapter to OkHttp, which also keeps the response of a refused upgrade. */
        WebSockets.Listener listener() {
            return new WebSockets.Listener(handler) {
                @Override
                public void onFailure(WebSocket webSocket, Throwable failure, Response response) {
                    if (response != null && response.code() != 101) {
                        negotiated.completeExceptionally(
                            new Refusal(response.code(), response.header("Content-Type"),
                                response.header("Retry-After")));
                    }
                    super.onFailure(webSocket, failure, response);
                }

                @Override
                public void onClosing(WebSocket webSocket, int code, String reason) {
                    super.onClosing(webSocket, code, reason);
                    cutLater(webSocket);
                }
            };
        }

        private final class Handler extends WebSocketStreamHandler {

            @Override
            public synchronized void open(String protocol, WebSocket webSocket) {
                super.open(protocol, webSocket);
                socket = webSocket;
                negotiated.complete(protocol);
            }

            /** A full output stream blocks here, on the connection's reading thread, until it is read. */
            @Override
            protected void handleMessage(int channel, InputStream message) throws IOException {
                if (channel == STDOUT) {
                    stdout.deliver(ByteBuffer.wrap(message.readAllBytes()));
                } else if (channel == STDERR && stderr != null) {
                    stderr.deliver(ByteBuffer.wrap(message.readAllBytes()));
                } else if (channel == STATUS) {
                    report(new String(message.readAllBytes(), StandardCharsets.UTF_8));
                    hangUp("done");
                }
            }

            @Override
            public void failure(Throwable failure) {
                super.failure(failure);
                negotiated.completeExceptionally(failure);
                IOException broken = new IOException("Pod exec stream failed: " + failure.getMessage(), failure);
                fail(broken);
                end(broken);
            }

            /**
             * The connection has ended, closed by either side or failed. The handler's own closing is
             * left out: it waits ten seconds for unsent input that now never goes, on the transport's
             * thread and ahead of its release of the socket, and nothing it closes is used here.
             */
            @Override
            public void close() {
                fail(new IOException(CLOSED_EARLY));
                end(null);
            }
        }

        private void report(String json) {
            V1Status status;
            try {
                status = Objects.requireNonNull(JSON.getGson().fromJson(json, V1Status.class), "status");
            } catch (RuntimeException e) {
                fail(new IOException("Pod exec reported no exit status: " + json, e));
                end(null);
                return;
            }
            Integer code = exitCodeOf(status);
            end(null);
            if (code == null) {
                fail(new IOException("Pod exec reported no exit status"
                    + (status.getMessage() == null ? "" : ": " + status.getMessage())));
            } else {
                exitCode.complete(code);
            }
        }

        private static Integer exitCodeOf(V1Status status) {
            if ("Success".equals(status.getStatus())) {
                return 0;
            }
            if (!"NonZeroExitCode".equals(status.getReason()) || status.getDetails() == null
                || status.getDetails().getCauses() == null) {
                return null;
            }
            return status.getDetails().getCauses().stream()
                .filter(cause -> "ExitCode".equals(cause.getReason()))
                .map(V1StatusCause::getMessage)
                .map(Integer::valueOf)
                .findFirst()
                .orElse(null);
        }

        private void fail(IOException failure) {
            exitCode.completeExceptionally(failure);
        }

        private void end(IOException failure) {
            stdout.end(failure);
            if (stderr != null) {
                stderr.end(failure);
            }
        }

        @Override
        public OutputStream stdin() {
            return stdin;
        }

        @Override
        public InputStream stdout() {
            return stdout;
        }

        @Override
        public InputStream stderr() {
            return stderr == null ? InputStream.nullInputStream() : stderr;
        }

        @Override
        public CompletableFuture<Integer> exitCode() {
            return exitCode;
        }

        private void hangUp(String reason) {
            socket.close(1000, reason);
            cutLater(socket);
        }

        /**
         * The close frame queues behind unsent input, which a server that has stopped reading never
         * takes, and no write times out: cut the connection, which by now has nothing left to deliver.
         * On a connection that has closed this does nothing.
         */
        private static void cutLater(WebSocket webSocket) {
            CompletableFuture.delayedExecutor(CLOSE_GRACE.toMillis(), TimeUnit.MILLISECONDS)
                .execute(webSocket::cancel);
        }

        @Override
        public void resize(int columns, int rows) {
            if (columns < 0 || rows < 0 || exitCode.isDone()) {
                return;
            }
            byte[] size = ("{\"Width\":" + columns + ",\"Height\":" + rows + "}").getBytes(StandardCharsets.UTF_8);
            try {
                handler.getOutputStream(RESIZE).write(size);
            } catch (IOException e) {
                // the connection has closed, so there is no terminal left to size
            }
        }

        @Override
        public void close() {
            fail(new IOException(CLOSED_EARLY));
            // An unread stream holds back the connection, including the server's reply to the close.
            stdout.close();
            if (stderr != null) {
                stderr.close();
            }
            if (socket != null) {
                hangUp("Closing");
            }
        }

        private final class Stdin extends OutputStream {

            private boolean closed;

            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, bytes.length);
                if (closed) {
                    throw new IOException("Pod exec stdin is closed");
                }
                for (int sent = 0; sent < length; sent += FRAME_BYTES) {
                    awaitRoom();
                    handler.getOutputStream(STDIN).write(bytes, offset + sent, Math.min(FRAME_BYTES, length - sent));
                }
            }

            private void awaitRoom() throws IOException {
                while (true) {
                    if (exitCode.isDone()) {
                        throw new IOException("Pod exec has ended");
                    }
                    if (socket.queueSize() <= SEND_QUEUE_BYTES) {
                        return;
                    }
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("Interrupted while writing to a pod exec");
                    }
                }
            }

            @Override
            public synchronized void close() throws IOException {
                if (!closed) {
                    closed = true;
                    handler.getOutputStream(STDIN).close();
                }
            }
        }

        /** The bytes received on one output channel and not yet read. */
        private static final class ChannelStream extends InputStream {

            /** With this many bytes unread, no more are taken from the connection. */
            private static final int BUFFER_BYTES = 32 * 1024;

            private final ArrayDeque<ByteBuffer> chunks = new ArrayDeque<>();
            private long buffered;
            private boolean ended;
            private boolean closed;
            private IOException failure;

            /** Takes one chunk, returning once there is room for another or the stream is closed. */
            synchronized void deliver(ByteBuffer chunk) {
                if (closed || !chunk.hasRemaining()) {
                    return;
                }
                chunks.add(chunk);
                buffered += chunk.remaining();
                notifyAll();
                while (buffered >= BUFFER_BYTES && !closed) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }

            synchronized void end(IOException cause) {
                if (!ended) {
                    ended = true;
                    failure = cause;
                    notifyAll();
                }
            }

            @Override
            public int read() throws IOException {
                byte[] single = new byte[1];
                return read(single, 0, 1) == -1 ? -1 : single[0] & 0xFF;
            }

            @Override
            public synchronized int read(byte[] bytes, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, bytes.length);
                if (length == 0) {
                    return 0;
                }
                while (chunks.isEmpty() && !ended && !closed) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("Interrupted while reading from a pod exec");
                    }
                }
                if (closed) {
                    throw new IOException("Stream closed");
                }
                ByteBuffer chunk = chunks.peek();
                if (chunk == null) {
                    if (failure != null) {
                        throw new IOException(failure.getMessage(), failure);
                    }
                    return -1;
                }
                int read = Math.min(length, chunk.remaining());
                chunk.get(bytes, offset, read);
                if (!chunk.hasRemaining()) {
                    chunks.remove();
                }
                buffered -= read;
                notifyAll();
                return read;
            }

            @Override
            public synchronized void close() {
                if (!closed) {
                    closed = true;
                    chunks.clear();
                    buffered = 0;
                    notifyAll();
                }
            }
        }
    }
}
