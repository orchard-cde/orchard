package dev.orchard.gateway.acorn;

import dev.orchard.gateway.acorn.protocol.Frame;
import dev.orchard.gateway.acorn.protocol.FrameType;
import dev.orchard.gateway.acorn.protocol.Messages;
import dev.orchard.gateway.acorn.protocol.ProtocolException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One acorn daemon's connection to the gateway: a WebSocket byte stream
 * carrying v1 frames. The gateway speaks first ({@code HELLO}), the agent
 * answers {@code HELLO_OK}, and only then is the connection offered to the
 * registry. Inbound bytes are reassembled into frames and dispatched to the
 * stream handlers; outbound frames are serialized through one lock so
 * concurrent streams never interleave.
 */
public final class AcornConnection {

    private static final Logger log = LoggerFactory.getLogger(AcornConnection.class);
    static final String GATEWAY_BUILD = "orchard-gateway";

    /** The wire under the frames: one binary WebSocket message per frame. */
    public interface Transport {
        void send(byte[] frameBytes) throws IOException;

        void close();
    }

    private final UUID groveId;
    private final Transport transport;
    private final Runnable onHelloOk;
    private final Runnable onClose;

    private final Map<Integer, AcornStream> streams = new ConcurrentHashMap<>();
    /** The next odd id; every odd id below it has been opened. Written under {@code writeLock}. */
    private volatile int nextStreamId = 1;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object writeLock = new Object();

    private volatile boolean helloOkReceived;
    private volatile Messages.HelloOk helloOk;

    private final ByteArrayOutputStream inbound = new ByteArrayOutputStream();

    public AcornConnection(UUID groveId, Transport transport, Runnable onHelloOk, Runnable onClose) {
        this.groveId = groveId;
        this.transport = transport;
        this.onHelloOk = onHelloOk;
        this.onClose = onClose;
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
        // The agent requires ids in increasing order, so allocation and write are one step.
        synchronized (writeLock) {
            int id = nextStreamId;
            if (id < 0) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("acorn stream id space exhausted for grove " + groveId));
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

    void sendFrame(Frame frame) throws IOException {
        if (closed.get()) {
            throw new IOException("acorn connection for grove " + groveId + " is closed");
        }
        byte[] wire = frame.encoded();
        synchronized (writeLock) {
            transport.send(wire);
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

    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        IOException cause = new IOException("acorn connection for grove " + groveId + " closed");
        List<AcornStream> open = List.copyOf(streams.values());
        streams.clear();
        for (AcornStream stream : open) {
            stream.failAll(cause);
        }
        try {
            transport.close();
        } catch (RuntimeException ignored) {
            // Already gone.
        }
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
