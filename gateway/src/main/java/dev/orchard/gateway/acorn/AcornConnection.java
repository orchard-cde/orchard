package dev.orchard.gateway.acorn;

import dev.orchard.gateway.acorn.protocol.Frame;
import dev.orchard.gateway.acorn.protocol.FrameType;
import dev.orchard.gateway.acorn.protocol.Messages;
import dev.orchard.gateway.acorn.protocol.ProtocolException;
import dev.orchard.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One acorn daemon's connection to the gateway: a WebSocket byte stream
 * carrying v1 frames. The gateway speaks first ({@code HELLO}), the agent
 * answers {@code HELLO_OK}, and only then is the connection offered to the
 * registry. Inbound bytes are reassembled into frames and dispatched to the
 * stream handlers.
 *
 * <p>Only the connection's writer thread touches the wire. Sending a frame queues
 * it and returns, because callers include SSH I/O threads that every grove
 * shares. {@code DATA} senders, which are each stream's own thread, then wait for
 * their frame to be written; everything else is bounded per connection, by
 * {@code orchard.gateway.acorn-max-queued-control-bytes}. A write that stalls is ended by the
 * transport's owner, which closes this connection.
 */
public final class AcornConnection {

    private static final Logger log = LoggerFactory.getLogger(AcornConnection.class);
    static final String GATEWAY_BUILD = "orchard-gateway";
    /** The default limit on queued frames nobody waits on. */
    static final int MAX_QUEUED_CONTROL_BYTES = GatewayProperties.DEFAULT_ACORN_MAX_QUEUED_CONTROL_BYTES;
    /**
     * Streams open at once on one connection. Each may buffer a window of unread data, so
     * this bounds what one grove can make the gateway hold.
     */
    static final int MAX_OPEN_STREAMS = 256;
    /** How long a closing connection may take to write what is queued, such as {@code ERROR}. */
    private static final long CLOSE_GRACE_MILLIS = 1_000;

    /** The wire under the frames: one binary WebSocket message per frame. */
    public interface Transport {
        void send(byte[] frameBytes) throws IOException;

        void close();
    }

    private final UUID groveId;
    private final Transport transport;
    private final Runnable onHelloOk;
    private final Runnable onClose;
    /** Queued frames nobody waits on, beyond which the daemon is not keeping up and is dropped. */
    private final int maxQueuedControlBytes;

    private final Map<Integer, AcornStream> streams = new ConcurrentHashMap<>();
    /** The next odd id; every odd id below it has been opened. Written under {@code openLock}. */
    private volatile int nextStreamId = 1;
    private final AtomicBoolean closed = new AtomicBoolean();
    /** Keeps {@code OPEN} frames queued in stream id order. */
    private final Object openLock = new Object();

    /** A queued frame; {@code written} is null when nobody waits for it. */
    private record Outbound(byte[] wire, CompletableFuture<Void> written) {}

    /** The send queue, guarded by itself, as are the fields below it. */
    private final Deque<Outbound> outbound = new ArrayDeque<>();
    private Outbound writing;
    private long queuedControlBytes;
    private boolean draining;
    private boolean transportDone;
    private final AtomicBoolean transportClosed = new AtomicBoolean();

    private volatile boolean helloOkReceived;
    private volatile Messages.HelloOk helloOk;

    private final ByteArrayOutputStream inbound = new ByteArrayOutputStream();

    /** With the default limit on queued control frames. */
    public AcornConnection(UUID groveId, Transport transport, Runnable onHelloOk, Runnable onClose) {
        this(groveId, transport, onHelloOk, onClose, MAX_QUEUED_CONTROL_BYTES);
    }

    public AcornConnection(UUID groveId, Transport transport, Runnable onHelloOk, Runnable onClose,
                           int maxQueuedControlBytes) {
        this.groveId = groveId;
        this.transport = transport;
        this.onHelloOk = onHelloOk;
        this.onClose = onClose;
        this.maxQueuedControlBytes = maxQueuedControlBytes;
        Thread.ofVirtual().name("acorn-write-" + groveId).start(this::writeLoop);
    }

    int maxQueuedControlBytes() {
        return maxQueuedControlBytes;
    }

    public UUID groveId() {
        return groveId;
    }

    public boolean isClosed() {
        return closed.get();
    }

    public boolean helloOkReceived() {
        return helloOkReceived;
    }

    public Optional<Messages.HelloOk> helloOk() {
        return Optional.ofNullable(helloOk);
    }

    /** Sends the gateway's {@code HELLO}. Called once, right after the upgrade. */
    public void start() throws IOException {
        sendFrame(new Frame(FrameType.HELLO, 0, new Messages.Hello(Frame.VERSION, GATEWAY_BUILD).encode()));
    }

    /**
     * Opens a stream by sending {@code open}. The future completes with the
     * stream on {@code OPEN_OK} and fails with the agent's {@code OPEN_ERR}
     * message, or when the stream or connection is torn down first.
     */
    public CompletableFuture<AcornStream> openStream(Messages.Message open) {
        byte[] payload;
        try {
            payload = open.encode();
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
        AcornStream stream;
        // The agent requires ids in increasing order, so allocation and queueing are one step.
        synchronized (openLock) {
            int id = nextStreamId;
            if (id < 0) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("acorn stream id space exhausted for grove " + groveId));
            }
            if (streams.size() >= MAX_OPEN_STREAMS) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "too many open acorn streams for this grove (" + MAX_OPEN_STREAMS + ")"));
            }
            nextStreamId = id + 2;
            stream = new AcornStream(groveId, id, this);
            streams.put(id, stream);
            try {
                sendFrame(new Frame(open.type(), id, payload));
            } catch (IOException e) {
                streams.remove(id, stream);
                stream.failOpen(e);
                return stream.openFuture();
            }
        }
        // A caller that gives up on the open (timeout or cancel) releases it on the agent.
        AcornStream opening = stream;
        opening.openFuture().whenComplete((opened, error) -> {
            if (error instanceof TimeoutException || error instanceof CancellationException) {
                opening.close();
            }
        });
        return opening.openFuture();
    }

    void removeStream(int id) {
        streams.remove(id);
    }

    /** Queues {@code frame} for the writer. Never blocks on the wire. */
    void sendFrame(Frame frame) throws IOException {
        enqueue(frame, null);
    }

    /** As {@link #sendFrame}, completing when the frame has been written or cannot be. */
    CompletableFuture<Void> sendData(Frame frame) throws IOException {
        CompletableFuture<Void> written = new CompletableFuture<>();
        enqueue(frame, written);
        return written;
    }

    private void enqueue(Frame frame, CompletableFuture<Void> written) throws IOException {
        byte[] wire = frame.encoded();
        synchronized (outbound) {
            if (closed.get()) {
                throw closedError();
            }
            if (written != null || queuedControlBytes <= maxQueuedControlBytes) {
                if (written == null) {
                    queuedControlBytes += wire.length;
                }
                outbound.add(new Outbound(wire, written));
                outbound.notifyAll();
                return;
            }
        }
        log.warn("acorn grove {} is not taking frames; dropping its connection", groveId);
        // Not on this thread: the caller may hold a stream's lock, or be an SSH I/O thread.
        Thread.startVirtualThread(this::close);
        throw new IOException("acorn connection for grove " + groveId + " is not taking frames");
    }

    private IOException closedError() {
        return new IOException("acorn connection for grove " + groveId + " is closed");
    }

    /** Waits until everything queued has been written, and a closed connection's transport closed. */
    void flush() {
        synchronized (outbound) {
            while (closed.get() ? !transportDone : draining || !outbound.isEmpty()) {
                try {
                    outbound.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void writeLoop() {
        try {
            while (true) {
                Outbound next;
                synchronized (outbound) {
                    while (outbound.isEmpty() && !closed.get()) {
                        outbound.wait();
                    }
                    next = outbound.poll();
                    if (next == null) {
                        break;
                    }
                    writing = next;
                    draining = true;
                    if (next.written() == null) {
                        queuedControlBytes -= next.wire().length;
                    }
                }
                write(next);
                synchronized (outbound) {
                    writing = null;
                    draining = false;
                    outbound.notifyAll();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closeTransport();
        synchronized (outbound) {
            transportDone = true;
            outbound.notifyAll();
        }
    }

    private void write(Outbound next) {
        try {
            transport.send(next.wire());
            if (next.written() != null) {
                next.written().complete(null);
            }
        } catch (IOException | RuntimeException e) {
            log.debug("acorn grove {} write failed: {}", groveId, e.toString());
            if (next.written() != null) {
                next.written().completeExceptionally(e);
            }
            close();
        }
    }

    private void closeTransport() {
        if (transportClosed.compareAndSet(false, true)) {
            try {
                transport.close();
            } catch (RuntimeException ignored) {
                // Already gone.
            }
        }
    }

    /** Feeds inbound wire bytes; complete frames are dispatched in order. */
    public void onBytes(byte[] bytes) {
        if (closed.get()) {
            return;
        }
        synchronized (inbound) {
            inbound.writeBytes(bytes);
            byte[] buffered = inbound.toByteArray();
            int pos = 0;
            while (!closed.get() && buffered.length - pos >= Frame.HEADER_LEN) {
                int payloadLen = u32(buffered, pos + 12);
                if (payloadLen < 0 || payloadLen > Frame.MAX_PAYLOAD) {
                    protocolError(new ProtocolException("payload_too_large", "payload_len " + payloadLen));
                    return;
                }
                if (buffered.length - pos < Frame.HEADER_LEN + payloadLen) {
                    break;
                }
                Frame frame;
                try {
                    frame = Frame.decode(Arrays.copyOfRange(buffered, pos, pos + Frame.HEADER_LEN + payloadLen));
                } catch (ProtocolException e) {
                    protocolError(e);
                    return;
                }
                pos += Frame.HEADER_LEN + payloadLen;
                dispatch(frame);
            }
            byte[] rest = Arrays.copyOfRange(buffered, pos, buffered.length);
            inbound.reset();
            inbound.writeBytes(rest);
        }
    }

    /** The wire ended (WebSocket closed or read failed): tear everything down. */
    public void onTransportClosed() {
        close();
    }

    /**
     * Tears the connection down without waiting for the wire: the writer sends what
     * is queued and closes the transport, which is closed under it if it takes too long.
     */
    public void close() {
        synchronized (outbound) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            outbound.notifyAll();
        }
        IOException cause = new IOException("acorn connection for grove " + groveId + " closed");
        List<AcornStream> open = List.copyOf(streams.values());
        streams.clear();
        for (AcornStream stream : open) {
            stream.failAll(cause);
        }
        // Release DATA senders now: the write in progress may never return.
        List<CompletableFuture<Void>> waiting = new ArrayList<>();
        synchronized (outbound) {
            if (writing != null && writing.written() != null) {
                waiting.add(writing.written());
            }
            outbound.removeIf(frame -> {
                if (frame.written() == null) {
                    return false;
                }
                waiting.add(frame.written());
                return true;
            });
        }
        waiting.forEach(written -> written.completeExceptionally(cause));
        CompletableFuture.delayedExecutor(CLOSE_GRACE_MILLIS, TimeUnit.MILLISECONDS, Thread::startVirtualThread)
                .execute(this::closeTransport);
        onClose.run();
    }

    private void dispatch(Frame frame) {
        try {
            if (!helloOkReceived) {
                dispatchHandshake(frame);
                return;
            }
            switch (frame.type()) {
                case HELLO_OK -> violate(frame, "duplicate HELLO_OK");
                case HELLO -> violate(frame, "agent must not send HELLO");
                case ERROR -> dispatchSessionError(frame);
                case OPEN_OK -> onStream(frame, AcornStream::completeOpen);
                case OPEN_ERR -> {
                    Messages.OpenErr err = (Messages.OpenErr) Messages.decode(frame.type(), frame.payload());
                    onStream(frame, s -> s.failOpen(new AcornStream.OpenException(err.code(), err.message())));
                }
                case DATA -> onStream(frame, s -> s.receiveData(frame.payload(), false));
                case STDERR -> onStream(frame, s -> s.receiveData(frame.payload(), true));
                case WINDOW -> {
                    Messages.Window window = (Messages.Window) Messages.decode(frame.type(), frame.payload());
                    onStream(frame, s -> s.receiveWindow(window.budget()));
                }
                case EXIT -> {
                    Messages.Exit exit = (Messages.Exit) Messages.decode(frame.type(), frame.payload());
                    onStream(frame, s -> s.receiveExit(exit.status()));
                }
                case STREAM_ERR -> {
                    Messages.StreamErr err = (Messages.StreamErr) Messages.decode(frame.type(), frame.payload());
                    onStream(frame, s -> s.receiveStreamError(new AcornStream.StreamException(err.code(), err.message())));
                }
                case CLOSE_WRITE -> {
                    requireEmpty(frame);
                    onStream(frame, AcornStream::receiveCloseWrite);
                }
                case CLOSE_READ -> {
                    requireEmpty(frame);
                    onStream(frame, AcornStream::receiveCloseRead);
                }
                case CLOSE -> {
                    requireEmpty(frame);
                    onStream(frame, AcornStream::receiveClose);
                }
                case OPEN_SHELL, OPEN_EXEC, OPEN_SFTP, OPEN_TCP, WINCH, SIGNAL ->
                        violate(frame, "agent must not send " + frame.type());
            }
        } catch (ProtocolException e) {
            protocolError(e);
        } catch (RuntimeException e) {
            // A handler (SSH side) threw; that is this stream's problem, not the wire's.
            log.warn("acorn grove {} stream {} handler failed", groveId, frame.streamId(), e);
            AcornStream stream = streams.get(frame.streamId());
            if (stream != null) {
                stream.abort(e);
            }
        }
    }

    private void dispatchHandshake(Frame frame) {
        if (frame.type() == FrameType.ERROR) {
            Messages.SessionError error = (Messages.SessionError) Messages.decode(frame.type(), frame.payload());
            log.warn("acorn grove {} sent ERROR before HELLO_OK: code {}: {}", groveId, error.code(), error.message());
            close();
            return;
        }
        if (frame.type() != FrameType.HELLO_OK || frame.streamId() != 0) {
            violate(frame, "expected HELLO_OK first");
            return;
        }
        Messages.HelloOk ok = (Messages.HelloOk) Messages.decode(frame.type(), frame.payload());
        if (ok.version() != Frame.VERSION) {
            log.warn("acorn grove {} speaks protocol version {}, gateway speaks {}",
                    groveId, ok.version(), Frame.VERSION);
            sendSessionError(Messages.CODE_UNSUPPORTED_VERSION,
                    "agent protocol version " + ok.version() + ", gateway speaks " + Frame.VERSION);
            close();
            return;
        }
        helloOk = ok;
        helloOkReceived = true;
        log.info("acorn grove {} connected: agent {} ({}/{})", groveId, ok.agentVersion(), ok.os(), ok.arch());
        onHelloOk.run();
    }

    private void dispatchSessionError(Frame frame) {
        if (frame.streamId() != 0) {
            violate(frame, "ERROR off stream 0");
            return;
        }
        Messages.SessionError error = (Messages.SessionError) Messages.decode(frame.type(), frame.payload());
        log.warn("acorn grove {} ended the session: code {}: {}", groveId, error.code(), error.message());
        close();
    }

    /**
     * Runs {@code action} on the frame's stream. A frame for a stream that was opened and
     * has since closed or failed is late, not wrong, and is ignored.
     */
    private void onStream(Frame frame, Consumer<AcornStream> action) {
        int id = frame.streamId();
        if ((id & 1) == 0 || Integer.compareUnsigned(id, nextStreamId) >= 0) {
            throw new ProtocolException("unknown_stream", frame.type() + " on stream " + id);
        }
        AcornStream stream = streams.get(id);
        if (stream != null) {
            action.accept(stream);
        }
    }

    private void requireEmpty(Frame frame) {
        if (frame.payload().length != 0) {
            throw new ProtocolException("trailing_data", frame.type() + " with " + frame.payload().length + " payload bytes");
        }
    }

    private void violate(Frame frame, String why) {
        protocolError(new ProtocolException("protocol_violation", why + " (stream " + frame.streamId() + ")"));
    }

    private void protocolError(ProtocolException cause) {
        log.warn("acorn grove {} protocol error, closing: {}", groveId, cause.getMessage());
        sendSessionError(Messages.CODE_PROTOCOL, cause.getMessage());
        close();
    }

    private void sendSessionError(long code, String message) {
        try {
            sendFrame(new Frame(FrameType.ERROR, 0, new Messages.SessionError(code, message).encode()));
        } catch (IOException | RuntimeException ignored) {
            // Closing anyway.
        }
    }

    private static int u32(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }
}
