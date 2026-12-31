package dev.orchard.gateway.acorn;

import dev.orchard.gateway.acorn.protocol.Frame;
import dev.orchard.gateway.acorn.protocol.FrameType;
import dev.orchard.gateway.acorn.protocol.Messages;
import dev.orchard.gateway.acorn.protocol.ProtocolException;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * One multiplexed stream on an acorn connection, opened by the gateway with an
 * odd stream id. Flow control mirrors the agent side: each direction starts
 * with {@link Frame#INITIAL_WINDOW} of budget, each {@code DATA}/{@code STDERR}
 * frame is charged its payload length plus {@link Frame#FRAME_OVERHEAD}, the
 * receiver returns that charge with {@link #consumed} once its consumer has
 * taken the bytes, and {@link #send} blocks while the budget cannot pay for a
 * frame. One stalled stream therefore holds up only its own sender.
 * {@link #send} also waits for the wire; nothing else here does.
 *
 * <p>A stream ends with one {@code CLOSE} from each side, or with a
 * {@code STREAM_ERR} from either. Nothing is written for a stream after the
 * gateway's {@code CLOSE}.
 *
 * <p>Inbound events are delivered to the registered handlers in wire order.
 * Events that arrive before the matching handler is registered (the agent may
 * produce output the moment a stream opens) are queued and flushed on
 * registration, in order. A queued event holds back those behind it, so a
 * consumer must register a handler for every event the agent may send.
 */
public final class AcornStream {

    /** An open failed on the agent side, with the {@code OPEN_ERR} code and message. */
    public static final class OpenException extends RuntimeException {
        private final long code;

        public OpenException(long code, String message) {
            super(message);
            this.code = code;
        }

        public long code() {
            return code;
        }
    }

    /** The agent reset this stream with {@code STREAM_ERR}. */
    public static final class StreamException extends RuntimeException {
        private final long code;

        public StreamException(long code, String message) {
            super(message);
            this.code = code;
        }

        public long code() {
            return code;
        }
    }

    private sealed interface Event permits Data, Exit, RemoteCloseWrite, RemoteClose, Failed {}
    private record Data(byte[] payload, boolean stderr) implements Event {}
    private record Exit(long status) implements Event {}
    private record RemoteCloseWrite() implements Event {}
    private record RemoteClose() implements Event {}
    private record Failed(Throwable cause) implements Event {}

    private final UUID groveId;
    private final int id;
    private final AcornConnection connection;
    private final CompletableFuture<AcornStream> openFuture = new CompletableFuture<>();

    /** Held across "still open?" and queueing the frame, so nothing can follow {@code CLOSE}. */
    private final ReentrantLock wire = new ReentrantLock();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition budgetAvailable = lock.newCondition();
    /** What may still be sent on this stream; granted back by the agent's WINDOW frames. */
    private long sendBudget = Frame.INITIAL_WINDOW;
    /** Payload bytes and frames received from the agent, not yet returned with {@link #consumed}. */
    private int unreturnedBytes;
    private int unreturnedFrames;
    private boolean closed;
    private boolean closeWriteSent;
    private boolean readClosed;
    /** Only the reader thread touches these: one {@code EXIT} and one {@code CLOSE_WRITE} count. */
    private boolean exitReceived;
    private boolean closeWriteReceived;

    private final Object deliveryLock = new Object();
    private final Deque<Event> pending = new ArrayDeque<>();
    private BiConsumer<byte[], Boolean> dataHandler;
    private LongConsumer exitHandler;
    private Runnable closeWriteHandler;
    private Runnable closeHandler;
    private Consumer<Throwable> errorHandler;

    AcornStream(UUID groveId, int id, AcornConnection connection) {
        this.groveId = groveId;
        this.id = id;
        this.connection = connection;
    }

    public UUID groveId() {
        return groveId;
    }

    public int id() {
        return id;
    }

    CompletableFuture<AcornStream> openFuture() {
        return openFuture;
    }

    /** Registers the handler for inbound {@code DATA} (stderr {@code false}) and {@code STDERR} (true). */
    public void onData(BiConsumer<byte[], Boolean> handler) {
        synchronized (deliveryLock) {
            dataHandler = handler;
        }
        flushPending();
    }

    /** Registers the handler for the agent's {@code EXIT} status. */
    public void onExit(LongConsumer handler) {
        synchronized (deliveryLock) {
            exitHandler = handler;
        }
        flushPending();
    }

    /** Registers the handler for the agent's {@code CLOSE_WRITE}: no more output will arrive. */
    public void onCloseWrite(Runnable handler) {
        synchronized (deliveryLock) {
            closeWriteHandler = handler;
        }
        flushPending();
    }

    /** Registers the handler for the agent's {@code CLOSE}: the stream is complete. */
    public void onClose(Runnable handler) {
        synchronized (deliveryLock) {
            closeHandler = handler;
        }
        flushPending();
    }

    /** Registers the handler for the stream failing: reset, protocol error, or connection loss. */
    public void onError(Consumer<Throwable> handler) {
        synchronized (deliveryLock) {
            errorHandler = handler;
        }
        flushPending();
    }

    public boolean isClosed() {
        lock.lock();
        try {
            return closed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Sends bytes to the agent as {@code DATA}, in budget-sized pieces, blocking
     * while the agent has not returned budget. The caller keeps no ownership of
     * {@code data} after this returns.
     */
    public void send(byte[] data) throws IOException {
        send(data, 0, data.length);
    }

    public void send(byte[] data, int offset, int length) throws IOException {
        int pos = offset;
        int end = offset + length;
        while (pos < end) {
            byte[] chunk;
            lock.lock();
            try {
                while (sendBudget <= Frame.FRAME_OVERHEAD && !closed && !readClosed) {
                    try {
                        budgetAvailable.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted while sending on acorn stream " + id, e);
                    }
                }
                if (closed || readClosed) {
                    throw new IOException("acorn stream " + id + " is closed");
                }
                int take = (int) Math.min((long) (end - pos), sendBudget - Frame.FRAME_OVERHEAD);
                sendBudget -= take + Frame.FRAME_OVERHEAD;
                chunk = Arrays.copyOfRange(data, pos, pos + take);
                pos += take;
            } finally {
                lock.unlock();
            }
            try {
                awaitWritten(queueData(new Frame(FrameType.DATA, id, chunk)));
            } catch (InterruptedIOException e) {
                throw e; // the frame is still queued; the stream is not at fault
            } catch (IOException e) {
                markClosed(e);
                throw e;
            }
        }
    }

    private CompletableFuture<Void> queueData(Frame frame) throws IOException {
        wire.lock();
        try {
            if (isClosed()) {
                throw new IOException("acorn stream " + id + " is closed");
            }
            return connection.sendData(frame);
        } finally {
            wire.unlock();
        }
    }

    /** Waits outside {@code wire}, so a slow link never holds up closing the stream. */
    private void awaitWritten(CompletableFuture<Void> written) throws IOException {
        try {
            written.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while sending on acorn stream " + id);
        } catch (ExecutionException e) {
            throw new IOException("could not send on acorn stream " + id, e.getCause());
        }
    }

    /** Sends a control frame ({@code WINCH}, {@code SIGNAL}) on this stream. */
    public void sendControl(Messages.Message message) throws IOException {
        if (!sendIfOpen(new Frame(message.type(), id, message.encode()))) {
            throw new IOException("acorn stream " + id + " is closed");
        }
    }

    /** Sends {@code WINCH} with the new terminal size. */
    public void winch(long cols, long rows) throws IOException {
        sendControl(new Messages.Winch(cols, rows));
    }

    /** Sends {@code SIGNAL} to the stream's process. */
    public void signal(String name) throws IOException {
        sendControl(new Messages.Signal(name));
    }

    /**
     * Returns one delivered frame's charge to the agent as a {@code WINDOW} frame,
     * after the consumer has taken its bytes. Call it once for each delivery to
     * the data handler, with that delivery's length {@code n}.
     */
    public void consumed(int n) {
        if (n < 0) {
            throw new IllegalArgumentException("consumed must not be negative: " + n);
        }
        if (n == 0) {
            return;
        }
        lock.lock();
        try {
            if (unreturnedFrames == 0 || n > unreturnedBytes) {
                throw new IllegalArgumentException("consumed " + n + " bytes but " + unreturnedFrames
                        + " frames of " + unreturnedBytes + " bytes are outstanding on stream " + id);
            }
            unreturnedFrames--;
            unreturnedBytes -= n;
        } finally {
            lock.unlock();
        }
        try {
            sendIfOpen(new Frame(FrameType.WINDOW, id, new Messages.Window(n + Frame.FRAME_OVERHEAD).encode()));
        } catch (IOException e) {
            markClosed(e);
        }
    }

    /** Half-closes this stream's sending side ({@code CLOSE_WRITE}); the agent sees EOF but may still reply. */
    public void closeWrite() {
        lock.lock();
        try {
            if (closed || closeWriteSent) {
                return;
            }
            closeWriteSent = true;
        } finally {
            lock.unlock();
        }
        try {
            sendIfOpen(new Frame(FrameType.CLOSE_WRITE, id, new byte[0]));
        } catch (IOException e) {
            markClosed(e);
        }
    }

    /** Closes the stream outright ({@code CLOSE}) and wakes any blocked sender. */
    public void close() {
        if (end(new Frame(FrameType.CLOSE, id, new byte[0]))) {
            openFuture.completeExceptionally(new IOException("acorn stream " + id + " closed before it opened"));
        }
    }

    /** Closes the stream and reports {@code cause} to this side's error handler. */
    void abort(Throwable cause) {
        if (end(new Frame(FrameType.CLOSE, id, new byte[0]))) {
            openFuture.completeExceptionally(cause);
            enqueue(new Failed(cause));
        }
    }

    /** Sends {@code frame} unless the stream has already ended. */
    private boolean sendIfOpen(Frame frame) throws IOException {
        wire.lock();
        try {
            if (isClosed()) {
                return false;
            }
            connection.sendFrame(frame);
            return true;
        } finally {
            wire.unlock();
        }
    }

    /** Ends the stream with {@code last} as its final frame; false if it had already ended. */
    private boolean end(Frame last) {
        wire.lock();
        try {
            lock.lock();
            try {
                if (closed) {
                    return false;
                }
                closed = true;
                budgetAvailable.signalAll();
            } finally {
                lock.unlock();
            }
            try {
                connection.sendFrame(last);
            } catch (IOException ignored) {
                // The connection is going away anyway.
            }
        } finally {
            wire.unlock();
        }
        connection.removeStream(id);
        return true;
    }

    private void reset(long code, ProtocolException cause) {
        if (end(new Frame(FrameType.STREAM_ERR, id, new Messages.StreamErr(code, cause.getMessage()).encode()))) {
            openFuture.completeExceptionally(cause);
            enqueue(new Failed(cause));
        }
    }

    // --- agent-side events, called by AcornConnection on its reader thread ---

    void completeOpen() {
        openFuture.complete(this);
    }

    void failOpen(Throwable cause) {
        openFuture.completeExceptionally(cause);
        markClosed(cause);
    }

    void receiveData(byte[] payload, boolean stderr) {
        ProtocolException overflow = null;
        lock.lock();
        try {
            // An empty frame holds nothing, so it is dropped and costs no window.
            if (closed || payload.length == 0) {
                return;
            }
            int left = Frame.INITIAL_WINDOW - unreturnedBytes - unreturnedFrames * Frame.FRAME_OVERHEAD;
            if (payload.length + Frame.FRAME_OVERHEAD > left) {
                overflow = new ProtocolException("window_exceeded",
                        payload.length + " bytes with only " + left + " of window left");
            } else {
                unreturnedBytes += payload.length;
                unreturnedFrames++;
            }
        } finally {
            lock.unlock();
        }
        if (overflow != null) {
            // Overran the window it was granted: reset just this stream.
            reset(Messages.CODE_UNSUPPORTED, overflow);
            return;
        }
        enqueue(new Data(Arrays.copyOf(payload, payload.length), stderr));
    }

    void receiveWindow(long budget) {
        ProtocolException overflow = null;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            if (budget > 0xffffffffL - sendBudget) {
                overflow = new ProtocolException("budget_overflow",
                        "WINDOW of " + budget + " overflows the u32 budget");
            } else {
                sendBudget += budget;
                budgetAvailable.signalAll();
            }
        } finally {
            lock.unlock();
        }
        if (overflow != null) {
            reset(Messages.CODE_PROTOCOL, overflow);
        }
    }

    void receiveExit(long status) {
        if (!exitReceived) {
            exitReceived = true;
            enqueue(new Exit(status));
        }
    }

    void receiveCloseWrite() {
        if (!closeWriteReceived) {
            closeWriteReceived = true;
            enqueue(new RemoteCloseWrite());
        }
    }

    void receiveCloseRead() {
        lock.lock();
        try {
            readClosed = true;
            budgetAvailable.signalAll();
        } finally {
            lock.unlock();
        }
    }

    void receiveStreamError(StreamException cause) {
        markClosed(cause);
    }

    /** The agent sent {@code CLOSE} first: answer it and report the stream complete. */
    void receiveClose() {
        if (end(new Frame(FrameType.CLOSE, id, new byte[0]))) {
            openFuture.completeExceptionally(new IOException("acorn stream " + id + " closed before it opened"));
            enqueue(new RemoteClose());
        }
    }

    /** Connection-level teardown: fail the stream and wake its sender. */
    void failAll(Throwable cause) {
        markClosed(cause);
    }

    private void markClosed(Throwable cause) {
        lock.lock();
        try {
            if (closed) {
                // Still fail a never-completed open, but deliver no second error event.
                openFuture.completeExceptionally(cause != null ? cause : new IOException("acorn stream " + id + " closed"));
                return;
            }
            closed = true;
            budgetAvailable.signalAll();
        } finally {
            lock.unlock();
        }
        openFuture.completeExceptionally(cause != null ? cause : new IOException("acorn stream " + id + " closed"));
        connection.removeStream(id);
        if (cause != null) {
            enqueue(new Failed(cause));
        }
    }

    private void enqueue(Event event) {
        synchronized (deliveryLock) {
            pending.addLast(event);
        }
        flushPending();
    }

    private void flushPending() {
        synchronized (deliveryLock) {
            while (!pending.isEmpty()) {
                Event event = pending.peekFirst();
                Runnable deliver = deliverable(event);
                if (deliver == null) {
                    return;
                }
                pending.pollFirst();
                deliver.run();
            }
        }
    }

    /** The delivery action for {@code event} under the current handlers, or null if its handler is not registered yet. */
    private Runnable deliverable(Event event) {
        if (event instanceof Data data && dataHandler != null) {
            BiConsumer<byte[], Boolean> handler = dataHandler;
            return () -> handler.accept(data.payload(), data.stderr());
        }
        if (event instanceof Exit exit && exitHandler != null) {
            LongConsumer handler = exitHandler;
            return () -> handler.accept(exit.status());
        }
        if (event instanceof RemoteCloseWrite && closeWriteHandler != null) {
            Runnable handler = closeWriteHandler;
            return handler::run;
        }
        if (event instanceof RemoteClose && closeHandler != null) {
            Runnable handler = closeHandler;
            return handler::run;
        }
        if (event instanceof Failed failed && errorHandler != null) {
            Consumer<Throwable> handler = errorHandler;
            return () -> handler.accept(failed.cause());
        }
        return null;
    }
}
