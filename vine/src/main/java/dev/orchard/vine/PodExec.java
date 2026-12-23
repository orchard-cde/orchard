package dev.orchard.vine;

import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusCause;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.http.AsyncBody;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.http.Interceptor;
import io.fabric8.kubernetes.client.http.WebSocket;
import io.fabric8.kubernetes.client.http.WebSocketHandshakeException;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import io.fabric8.kubernetes.client.utils.URLUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Starts processes in one pod over the Kubernetes exec API.
 *
 * <p>This speaks the {@code v5.channel.k8s.io} WebSocket protocol itself, over the client's transport
 * and credentials: it is the first version that can close a process's standard input, and fabric8's
 * own exec stops at {@code v4}.
 */
public final class PodExec {

    private static final String PROTOCOL = "v5.channel.k8s.io";

    private final KubernetesClient client;
    private final PodRef pod;

    public PodExec(KubernetesClient client, PodRef pod) {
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
     *     {@link KubernetesClientException} with its status code as the cause.
     */
    public Session open(List<String> argv, boolean stdin, boolean tty) throws IOException {
        CompletableFuture<String> negotiated = new CompletableFuture<>();
        ExecSession session = new ExecSession(stdin, tty, client.getKubernetesSerialization());
        WebSocket socket;
        String protocol;
        try {
            long timeoutMs = client.getConfiguration().getRequestTimeout();
            CompletableFuture<WebSocket> connecting = recordingProtocol(negotiated).newWebSocketBuilder()
                .subprotocol(PROTOCOL)
                .uri(uri(argv, stdin, tty))
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .buildAsync(session);
            socket = await(connecting, timeoutMs);
            protocol = await(negotiated, timeoutMs);
        } catch (ExecutionException e) {
            throw refused(e.getCause());
        } catch (TimeoutException e) {
            session.close();
            throw couldNotStart("the server did not answer in time", e);
        } catch (RuntimeException e) {
            throw couldNotStart(e.getMessage(), e);
        }
        if (!PROTOCOL.equals(protocol)) {
            session.close();
            socket.sendClose(1000, "unsupported protocol");
            throw couldNotStart("the server did not negotiate " + PROTOCOL + " (it answered "
                + (protocol.isEmpty() ? "with no protocol" : protocol) + ")", null);
        }
        return session;
    }

    private static <T> T await(CompletableFuture<T> future, long timeoutMs)
        throws ExecutionException, TimeoutException, InterruptedIOException {
        try {
            return timeoutMs > 0 ? future.get(timeoutMs, TimeUnit.MILLISECONDS) : future.get();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while starting a pod exec");
        } catch (TimeoutException e) {
            future.cancel(true);
            throw e;
        }
    }

    /** The transport reports the upgrade response's headers only to interceptors. */
    private HttpClient recordingProtocol(CompletableFuture<String> negotiated) {
        Interceptor recorder = new Interceptor() {
            @Override
            public void after(HttpRequest request, HttpResponse<?> response,
                              AsyncBody.Consumer<List<ByteBuffer>> consumer) {
                if (response.code() == 101) {
                    negotiated.complete(Objects.requireNonNullElse(response.header("Sec-WebSocket-Protocol"), ""));
                }
            }
        };
        // A derived client shares the transport of the one it comes from, so it is never closed.
        return client.getHttpClient().newBuilder()
            .addOrReplaceInterceptor("orchard-exec-protocol", recorder)
            .build();
    }

    private URI uri(List<String> argv, boolean stdin, boolean tty) {
        URLUtils.URLBuilder url = new URLUtils.URLBuilder(URLUtils.join(client.getMasterUrl().toString(),
            "api", "v1", "namespaces", pod.namespace(), "pods", pod.name(), "exec"));
        argv.forEach(argument -> url.addQueryParameter("command", argument));
        if (stdin) {
            url.addQueryParameter("stdin", "true");
        }
        url.addQueryParameter("stdout", "true");
        url.addQueryParameter(tty ? "tty" : "stderr", "true");
        return URI.create(url.toString());
    }

    private IOException refused(Throwable failure) {
        if (!(failure instanceof WebSocketHandshakeException handshake)) {
            return couldNotStart(failure.getMessage(), failure);
        }
        int code = handshake.getResponse().code();
        String type = handshake.getResponse().header("Content-Type");
        // An API server refuses a subprotocol it does not serve with a bare 403; its own refusals,
        // RBAC's among them, carry a JSON Status.
        if (code == 403 && (type == null || !type.contains("json"))) {
            return couldNotStart("HTTP 403 with no API status: the server does not serve " + PROTOCOL
                + ", or something in front of it refused the upgrade", null);
        }
        String refusal = "pods/exec in " + pod.namespace() + "/" + pod.name() + " was refused with HTTP " + code;
        return couldNotStart("HTTP " + code, new KubernetesClientException(refusal, code, null));
    }

    private IOException couldNotStart(String reason, Throwable cause) {
        return new IOException("Pod exec could not start in " + pod.namespace() + "/" + pod.name()
            + ": " + reason, cause);
    }

    /** The connection of one exec: every frame is a channel number followed by that channel's bytes. */
    private static final class ExecSession implements Session, WebSocket.Listener {

        private static final byte STDIN = 0;
        private static final byte STDOUT = 1;
        private static final byte STDERR = 2;
        private static final byte STATUS = 3;
        private static final byte RESIZE = 4;
        private static final byte CLOSE = (byte) 255;

        private static final String CLOSED_EARLY = "Pod exec closed before reporting an exit status";
        private static final int FRAME_BYTES = 32 * 1024;
        /** The transport drops the connection when much more than this is queued unsent. */
        private static final long SEND_QUEUE_BYTES = 1024 * 1024;

        private final KubernetesSerialization serialization;
        private final CompletableFuture<Integer> exitCode = new CompletableFuture<>();
        private final OutputStream stdin;
        private final ChannelStream stdout = new ChannelStream();
        private final ChannelStream stderr;
        private volatile WebSocket socket;

        ExecSession(boolean withStdin, boolean tty, KubernetesSerialization serialization) {
            this.serialization = serialization;
            this.stdin = withStdin ? new Stdin() : OutputStream.nullOutputStream();
            this.stderr = tty ? null : new ChannelStream();
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            socket = webSocket;
        }

        /**
         * The next message is requested only once this one is dealt with, and a full output stream
         * blocks here until it is read. Holding back the request instead would fail the connection:
         * the OkHttp transport gives an unrequested message 30 seconds.
         */
        @Override
        public void onMessage(WebSocket webSocket, ByteBuffer message) {
            byte channel = message.hasRemaining() ? message.get() : -1;
            if (channel == STDOUT) {
                stdout.deliver(message);
            } else if (channel == STDERR && stderr != null) {
                stderr.deliver(message);
            } else if (channel == STATUS) {
                report(StandardCharsets.UTF_8.decode(message).toString());
                webSocket.sendClose(1000, "done");
            }
            webSocket.request();
        }

        @Override
        public void onClose(WebSocket webSocket, int code, String reason) {
            fail(new IOException(CLOSED_EARLY));
            end(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable failure) {
            IOException broken = new IOException("Pod exec stream failed: " + failure.getMessage(), failure);
            fail(broken);
            end(broken);
        }

        private void report(String json) {
            Status status;
            try {
                status = Objects.requireNonNull(serialization.unmarshal(json, Status.class), "status");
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

        private static Integer exitCodeOf(Status status) {
            if ("Success".equals(status.getStatus())) {
                return 0;
            }
            if (!"NonZeroExitCode".equals(status.getReason()) || status.getDetails() == null) {
                return null;
            }
            return status.getDetails().getCauses().stream()
                .filter(cause -> "ExitCode".equals(cause.getReason()))
                .map(StatusCause::getMessage)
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

        @Override
        public void resize(int columns, int rows) {
            if (columns < 0 || rows < 0 || exitCode.isDone()) {
                return;
            }
            byte[] size = ("{\"Width\":" + columns + ",\"Height\":" + rows + "}").getBytes(StandardCharsets.UTF_8);
            socket.send(frame(RESIZE, size, 0, size.length));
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
                socket.sendClose(1000, "Closing");
            }
        }

        private static ByteBuffer frame(byte channel, byte[] bytes, int offset, int length) {
            return ByteBuffer.allocate(length + 1).put(channel).put(bytes, offset, length).flip();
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
                    ByteBuffer frame = frame(STDIN, bytes, offset + sent, Math.min(FRAME_BYTES, length - sent));
                    if (!socket.send(frame)) {
                        throw new IOException("Pod exec connection is closed");
                    }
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
            public synchronized void close() {
                if (!closed) {
                    closed = true;
                    socket.send(ByteBuffer.wrap(new byte[] {CLOSE, STDIN}));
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
