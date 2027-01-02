package org.orchard.gateway.acorn;

import org.orchard.gateway.acorn.protocol.Frame;
import org.orchard.gateway.acorn.protocol.FrameType;
import org.orchard.gateway.acorn.protocol.Messages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AcornConnectionTest {

    /** The per-frame charge both sides of the protocol agree on; the agent pins the same number. */
    private static final int OVERHEAD = 64;

    /** Records every frame the gateway writes. */
    static final class FakeTransport implements AcornConnection.Transport {
        final List<byte[]> sent = new CopyOnWriteArrayList<>();
        final AtomicBoolean closed = new AtomicBoolean();

        @Override
        public void send(byte[] frameBytes) {
            sent.add(frameBytes);
        }

        @Override
        public void close() {
            closed.set(true);
        }

        AcornConnection connection;

        List<Frame> frames() {
            connection.flush();
            return sent.stream().map(Frame::decode).toList();
        }

        List<Frame> framesOf(FrameType type) {
            return frames().stream().filter(f -> f.type() == type).toList();
        }
    }

    private final UUID groveId = UUID.randomUUID();
    private final FakeTransport transport = new FakeTransport();
    private final AtomicBoolean helloOkCallback = new AtomicBoolean();
    private AcornConnection connection;

    private AcornConnection newConnection() throws IOException {
        connection = new AcornConnection(groveId, transport,
                () -> helloOkCallback.set(true), () -> {});
        transport.connection = connection;
        connection.start();
        return connection;
    }

    private void agentSends(Frame frame) {
        connection.onBytes(frame.encoded());
    }

    private void handshake() {
        agentSends(new Frame(FrameType.HELLO_OK, 0,
                new Messages.HelloOk(1, "test-agent", "linux", "amd64", 0).encode()));
    }

    private AcornStream openStream() throws Exception {
        var future = connection.openStream(new Messages.OpenExec("cat", Map.of(), ""));
        AcornStream stream = future.get(5, TimeUnit.SECONDS);
        return stream;
    }

    @Test
    void startSendsHello_andHelloOkCompletesTheHandshake() throws Exception {
        newConnection();

        Frame hello = transport.framesOf(FrameType.HELLO).get(0);
        assertThat(hello.streamId()).isZero();
        assertThat((Messages.Hello) Messages.decode(hello.type(), hello.payload())).satisfies(h -> {
            assertThat(h.version()).isEqualTo(1);
            assertThat(h.gatewayBuild()).isNotBlank();
        });

        handshake();

        assertThat(helloOkCallback).isTrue();
        assertThat(connection.helloOk()).isPresent();
        assertThat(connection.isClosed()).isFalse();
    }

    @Test
    void frameBeforeHelloOk_isAProtocolErrorClosingTheConnection() throws Exception {
        newConnection();

        agentSends(new Frame(FrameType.DATA, 1, "x".getBytes(StandardCharsets.UTF_8)));

        assertThat(connection.isClosed()).isTrue();
        // The writer thread sends what is queued and then closes the transport; wait for it.
        connection.flush();
        assertThat(transport.closed).isTrue();
        assertThat(transport.framesOf(FrameType.ERROR)).singleElement().satisfies(f -> {
            Messages.SessionError error = (Messages.SessionError) Messages.decode(f.type(), f.payload());
            assertThat(error.code()).isEqualTo(Messages.CODE_PROTOCOL);
        });
    }

    @Test
    void helloOkWithWrongVersion_isRefusedWithUnsupportedVersion() throws Exception {
        newConnection();

        agentSends(new Frame(FrameType.HELLO_OK, 0,
                new Messages.HelloOk(99, "test-agent", "linux", "amd64", 0).encode()));

        assertThat(connection.isClosed()).isTrue();
        assertThat(transport.framesOf(FrameType.ERROR)).singleElement().satisfies(f -> {
            Messages.SessionError error = (Messages.SessionError) Messages.decode(f.type(), f.payload());
            assertThat(error.code()).isEqualTo(Messages.CODE_UNSUPPORTED_VERSION);
        });
    }

    @Test
    void openOkCompletesOpen_andDataExitCloseWriteReachTheHandlers() throws Exception {
        newConnection();
        handshake();
        var future = connection.openStream(new Messages.OpenExec("echo hi", Map.of("A", "B"), "/w"));

        Frame open = transport.framesOf(FrameType.OPEN_EXEC).get(0);
        assertThat(open.streamId()).isEqualTo(1);
        assertThat((Messages.OpenExec) Messages.decode(open.type(), open.payload()))
                .satisfies(o -> assertThat(o.command()).isEqualTo("echo hi"));

        // Each direction starts with an implicit window; the agent just accepts.
        agentSends(new Frame(FrameType.OPEN_OK, 1, new byte[0]));
        AcornStream stream = future.get(5, TimeUnit.SECONDS);

        List<String> data = new CopyOnWriteArrayList<>();
        AtomicLong exit = new AtomicLong(-1);
        AtomicBoolean closeWrite = new AtomicBoolean();
        stream.onData((bytes, stderr) -> {
            data.add(new String(bytes, StandardCharsets.UTF_8) + (stderr ? "|err" : ""));
            stream.consumed(bytes.length);
        });
        stream.onExit(exit::set);
        stream.onCloseWrite(() -> closeWrite.set(true));

        agentSends(new Frame(FrameType.DATA, 1, "hi\n".getBytes(StandardCharsets.UTF_8)));
        agentSends(new Frame(FrameType.STDERR, 1, "warn".getBytes(StandardCharsets.UTF_8)));
        agentSends(new Frame(FrameType.EXIT, 1, new Messages.Exit(7).encode()));
        agentSends(new Frame(FrameType.CLOSE_WRITE, 1, new byte[0]));

        assertThat(data).containsExactly("hi\n", "warn|err");
        assertThat(exit).hasValue(7);
        assertThat(closeWrite).isTrue();
        // Both payloads were consumed, so both budgets came back as WINDOW frames.
        assertThat(transport.framesOf(FrameType.WINDOW)).extracting(f -> ((Messages.Window) Messages.decode(f.type(), f.payload())).budget())
                .containsExactly(3L + OVERHEAD, 4L + OVERHEAD);
    }

    @Test
    void openErrFailsTheOpenFutureWithTheAgentsMessage() throws Exception {
        newConnection();
        handshake();
        var future = connection.openStream(new Messages.OpenTcp("127.0.0.1", 9));

        agentSends(new Frame(FrameType.OPEN_ERR, 1,
                new Messages.OpenErr(Messages.CODE_UNSUPPORTED, "dial refused").encode()));

        assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(AcornStream.OpenException.class)
                .hasRootCauseMessage("dial refused");
    }

    @Test
    void winchCloseWriteAndCloseAreFramedOnTheStream() throws Exception {
        newConnection();
        handshake();
        var future = connection.openStream(new Messages.OpenShell(80, 24, "xterm", Map.of(), "", "", new byte[0], ""));
        agentSends(new Frame(FrameType.OPEN_OK, 1, new byte[0]));
        AcornStream stream = future.get(5, TimeUnit.SECONDS);

        stream.winch(100, 40);
        stream.closeWrite();
        stream.close();

        List<FrameType> types = transport.frames().stream().map(Frame::type).toList();
        assertThat(types).containsSubsequence(FrameType.WINCH, FrameType.CLOSE_WRITE, FrameType.CLOSE);
        Frame winch = transport.framesOf(FrameType.WINCH).get(0);
        assertThat(winch.streamId()).isEqualTo(1);
        assertThat((Messages.Winch) Messages.decode(winch.type(), winch.payload()))
                .satisfies(w -> {
                    assertThat(w.cols()).isEqualTo(100);
                    assertThat(w.rows()).isEqualTo(40);
                });
        assertThat(transport.framesOf(FrameType.CLOSE_WRITE).get(0).payload()).isEmpty();
        assertThat(transport.framesOf(FrameType.CLOSE).get(0).payload()).isEmpty();
    }

    @Test
    void unconsumedStreamStallsAtTheWindowWhileAnotherStreamCompletes() throws Exception {
        newConnection();
        handshake();

        // Stream 1: the consumer takes the bytes but never returns budget.
        var first = connection.openStream(new Messages.OpenExec("cat", Map.of(), ""));
        agentSends(new Frame(FrameType.OPEN_OK, 1, new byte[0]));
        AcornStream stalled = first.get(5, TimeUnit.SECONDS);
        AtomicReference<Throwable> stalledError = new AtomicReference<>();
        List<Integer> stalledChunks = new CopyOnWriteArrayList<>();
        stalled.onData((bytes, stderr) -> stalledChunks.add(bytes.length));
        stalled.onError(stalledError::set);

        // Eight chunks whose charges add up to exactly the window.
        byte[] chunk = new byte[(32 << 10) - OVERHEAD];
        for (int i = 0; i < 8; i++) {
            agentSends(new Frame(FrameType.DATA, 1, chunk));
        }
        assertThat(stalledChunks).hasSize(8);
        assertThat(stalled.isClosed()).isFalse();
        // No budget came back for stream 1: the agent must stop there.
        assertThat(transport.framesOf(FrameType.WINDOW)).noneMatch(f -> f.streamId() == 1);

        // One byte past the window resets just this stream.
        agentSends(new Frame(FrameType.DATA, 1, new byte[1]));
        assertThat(stalled.isClosed()).isTrue();
        assertThat(stalledError.get()).isNotNull();
        assertThat(transport.framesOf(FrameType.STREAM_ERR)).singleElement()
                .satisfies(f -> assertThat(f.streamId()).isEqualTo(1));

        // Stream 2 is unaffected and runs to completion.
        var second = connection.openStream(new Messages.OpenExec("echo ok", Map.of(), ""));
        agentSends(new Frame(FrameType.OPEN_OK, 3, new byte[0]));
        AcornStream fine = second.get(5, TimeUnit.SECONDS);
        AtomicLong exit = new AtomicLong(-1);
        fine.onData((bytes, stderr) -> fine.consumed(bytes.length));
        fine.onExit(exit::set);
        agentSends(new Frame(FrameType.DATA, 3, "ok".getBytes(StandardCharsets.UTF_8)));
        agentSends(new Frame(FrameType.EXIT, 3, new Messages.Exit(0).encode()));

        assertThat(exit).hasValue(0);
        assertThat(transport.framesOf(FrameType.WINDOW)).anyMatch(f -> f.streamId() == 3);
        assertThat(connection.isClosed()).isFalse();
    }

    @Test
    void frameOverheadMatchesTheAgents() {
        assertThat(Frame.FRAME_OVERHEAD).isEqualTo(OVERHEAD);
    }

    @Test
    void oneByteFramesToAPausedConsumerStallAtTheWindow() throws Exception {
        newConnection();
        handshake();
        AcornStream stream = accepted(1);
        List<Integer> delivered = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        stream.onData((bytes, stderr) -> delivered.add(bytes.length));
        stream.onError(error::set);

        int fit = Frame.INITIAL_WINDOW / (1 + OVERHEAD);
        for (int i = 0; i < fit; i++) {
            agentSends(new Frame(FrameType.DATA, 1, new byte[1]));
        }
        assertThat(delivered).hasSize(fit);
        assertThat(stream.isClosed()).isFalse();

        agentSends(new Frame(FrameType.DATA, 1, new byte[1]));

        assertThat(stream.isClosed()).isTrue();
        assertThat(error.get()).hasMessageContaining("of window left");
        assertThat(delivered).hasSize(fit);
    }

    @Test
    void sendWaitsForAgentWindow_thenSendsInBudget() throws Exception {
        newConnection();
        handshake();
        var future = connection.openStream(new Messages.OpenExec("cat", Map.of(), ""));
        agentSends(new Frame(FrameType.OPEN_OK, 1, new byte[0]));
        AcornStream stream = future.get(5, TimeUnit.SECONDS);

        // The initial window is spent by a first send; the second must block until a WINDOW arrives.
        stream.send(new byte[Frame.INITIAL_WINDOW - OVERHEAD]);
        AtomicBoolean secondDone = new AtomicBoolean();
        Thread sender = Thread.ofVirtual().start(() -> {
            try {
                stream.send("tail".getBytes(StandardCharsets.UTF_8));
                secondDone.set(true);
            } catch (IOException ignored) {
                // Asserted via secondDone below.
            }
        });
        Thread.sleep(200);
        assertThat(secondDone).isFalse();

        // Budget for a frame's overhead alone carries no byte.
        agentSends(new Frame(FrameType.WINDOW, 1, new Messages.Window(OVERHEAD).encode()));
        Thread.sleep(100);
        assertThat(secondDone).isFalse();

        agentSends(new Frame(FrameType.WINDOW, 1, new Messages.Window(10).encode()));
        sender.join(5000);
        assertThat(secondDone).isTrue();
        assertThat(transport.framesOf(FrameType.DATA)).extracting(f -> f.payload().length)
                .containsExactly(Frame.INITIAL_WINDOW - OVERHEAD, 4);
    }

    @Test
    void dataArrivingBeforeHandlersAreRegisteredIsDeliveredOnRegistration() throws Exception {
        newConnection();
        handshake();
        var future = connection.openStream(new Messages.OpenExec("cat", Map.of(), ""));
        agentSends(new Frame(FrameType.OPEN_OK, 1, new byte[0]));
        AcornStream stream = future.get(5, TimeUnit.SECONDS);

        agentSends(new Frame(FrameType.DATA, 1, "early".getBytes(StandardCharsets.UTF_8)));
        agentSends(new Frame(FrameType.EXIT, 1, new Messages.Exit(3).encode()));

        List<String> data = new ArrayList<>();
        AtomicLong exit = new AtomicLong(-1);
        stream.onData((bytes, stderr) -> data.add(new String(bytes, StandardCharsets.UTF_8)));
        stream.onExit(exit::set);

        assertThat(data).containsExactly("early");
        assertThat(exit).hasValue(3);
    }

    @Test
    void connectionCloseFailsOpenStreams() throws Exception {
        newConnection();
        handshake();
        var future = connection.openStream(new Messages.OpenExec("sleep 9", Map.of(), ""));

        connection.close();

        assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IOException.class);
    }

    private AcornStream accepted(int id) throws Exception {
        var future = connection.openStream(new Messages.OpenExec("cat", Map.of(), ""));
        agentSends(new Frame(FrameType.OPEN_OK, id, new byte[0]));
        return future.get(5, TimeUnit.SECONDS);
    }

    /** Everything the contract lets arrive for a stream that is already gone. */
    private void agentSendsLateFrames(int id) {
        agentSends(new Frame(FrameType.WINDOW, id, new Messages.Window(5).encode()));
        agentSends(new Frame(FrameType.DATA, id, "late".getBytes(StandardCharsets.UTF_8)));
        agentSends(new Frame(FrameType.STDERR, id, "late".getBytes(StandardCharsets.UTF_8)));
        agentSends(new Frame(FrameType.CLOSE_WRITE, id, new byte[0]));
        agentSends(new Frame(FrameType.CLOSE_READ, id, new byte[0]));
        agentSends(new Frame(FrameType.EXIT, id, new Messages.Exit(0).encode()));
        agentSends(new Frame(FrameType.STREAM_ERR, id, new Messages.StreamErr(3, "late").encode()));
        agentSends(new Frame(FrameType.OPEN_OK, id, new byte[0]));
        agentSends(new Frame(FrameType.OPEN_ERR, id, new Messages.OpenErr(3, "late").encode()));
        agentSends(new Frame(FrameType.CLOSE, id, new byte[0]));
    }

    private long sentOn(FrameType type, int id) {
        return transport.framesOf(type).stream().filter(f -> f.streamId() == id).count();
    }

    @Test
    void closingAStream_ignoresTheAgentsReplyAndLateFrames() throws Exception {
        newConnection();
        handshake();
        AcornStream first = accepted(1);
        AcornStream second = accepted(3);

        first.close();
        agentSendsLateFrames(1);

        assertThat(connection.isClosed()).isFalse();
        assertThat(second.isClosed()).isFalse();
        assertThat(transport.framesOf(FrameType.ERROR)).isEmpty();
        assertThat(sentOn(FrameType.CLOSE, 1)).isEqualTo(1);
    }

    @Test
    void anAgentClose_isAnsweredOnce_andDeliveredAfterTheOutput() throws Exception {
        newConnection();
        handshake();
        AcornStream stream = accepted(1);

        agentSends(new Frame(FrameType.DATA, 1, "out".getBytes(StandardCharsets.UTF_8)));
        agentSends(new Frame(FrameType.EXIT, 1, new Messages.Exit(0).encode()));
        agentSends(new Frame(FrameType.CLOSE, 1, new byte[0]));
        List<String> events = new ArrayList<>();
        stream.onClose(() -> events.add("close"));
        stream.onExit(status -> events.add("exit"));
        stream.onData((bytes, stderr) -> events.add("data"));
        stream.close();

        assertThat(events).containsExactly("data", "exit", "close");
        assertThat(sentOn(FrameType.CLOSE, 1)).isEqualTo(1);
        assertThat(connection.isClosed()).isFalse();
    }

    @Test
    void anAgentStreamError_getsNoReply_andLaterFramesAreIgnored() throws Exception {
        newConnection();
        handshake();
        accepted(1);

        agentSends(new Frame(FrameType.STREAM_ERR, 1, new Messages.StreamErr(3, "boom").encode()));
        agentSendsLateFrames(1);

        assertThat(sentOn(FrameType.CLOSE, 1)).isZero();
        assertThat(connection.isClosed()).isFalse();
    }

    @Test
    void framesForEvenOrNeverOpenedIds_areStillViolations() throws Exception {
        for (int id : new int[]{2, 5}) {
            newConnection();
            handshake();
            accepted(1);
            agentSends(new Frame(FrameType.DATA, id, new byte[1]));
            assertThat(connection.isClosed()).as("stream " + id).isTrue();
        }
    }

    @Test
    void concurrentOpens_reachTheWireInIdOrder() throws Exception {
        newConnection();
        handshake();
        var start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 32; t++) {
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int i = 0; i < 200; i++) {
                    // Given up at once, so the open-stream cap is never reached.
                    connection.openStream(new Messages.OpenTcp("h", 1)).cancel(false);
                }
            }));
        }
        start.countDown();
        for (Thread thread : threads) {
            thread.join();
        }

        List<Integer> ids = transport.framesOf(FrameType.OPEN_TCP).stream().map(Frame::streamId).toList();
        assertThat(ids).hasSize(6400).isSorted();
    }

    @Test
    void abandoningAPendingOpen_closesItOnTheAgent() throws Exception {
        newConnection();
        handshake();
        var future = connection.openStream(new Messages.OpenExec("sleep 9", Map.of(), ""));

        future.orTimeout(10, TimeUnit.MILLISECONDS);
        assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(TimeoutException.class);
        for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
             sentOn(FrameType.CLOSE, 1) == 0 && System.nanoTime() < end; ) {
            Thread.sleep(5);
        }
        agentSendsLateFrames(1);

        assertThat(sentOn(FrameType.CLOSE, 1)).isEqualTo(1);
        assertThat(connection.isClosed()).isFalse();
    }

    @Test
    void nothingFollowsCloseOnAStream() throws Exception {
        newConnection();
        handshake();
        for (int i = 0; i < 300; i++) {
            int id = 1 + 2 * i;
            AcornStream stream = accepted(id);
            stream.onData((bytes, stderr) -> {
            });
            for (int n = 0; n < 64; n++) {
                agentSends(new Frame(FrameType.DATA, id, new byte[1]));
            }
            Thread consumer = Thread.ofPlatform().start(() -> {
                for (int n = 0; n < 64; n++) {
                    stream.consumed(1);
                }
            });
            stream.close();
            consumer.join();
        }

        Set<Integer> closed = new HashSet<>();
        for (Frame frame : transport.frames()) {
            assertThat(closed).as("%s after CLOSE", frame).doesNotContain(frame.streamId());
            if (frame.type() == FrameType.CLOSE) {
                closed.add(frame.streamId());
            }
        }
    }

    /** A link that takes nothing once paused: {@code send} blocks until the transport is closed. */
    static final class PausableTransport implements AcornConnection.Transport {
        final List<Frame> sent = new CopyOnWriteArrayList<>();
        final CountDownLatch closed = new CountDownLatch(1);
        volatile CountDownLatch paused;

        @Override
        public void send(byte[] frameBytes) throws IOException {
            CountDownLatch gate = paused;
            if (gate != null) {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                if (closed.getCount() == 0) {
                    throw new IOException("closed");
                }
            }
            sent.add(Frame.decode(frameBytes));
        }

        void pause() {
            paused = new CountDownLatch(1);
        }

        void resume() {
            CountDownLatch gate = paused;
            paused = null;
            gate.countDown();
        }

        @Override
        public void close() {
            closed.countDown();
            CountDownLatch gate = paused;
            if (gate != null) {
                gate.countDown();
            }
        }
    }

    private AcornStream acceptedOn(PausableTransport link, int id) throws Exception {
        if (connection == null) {
            connection = new AcornConnection(groveId, link, () -> {
            }, () -> {
            });
            connection.start();
            handshake();
        }
        return accepted(id);
    }

    /** Sends {@code bytes} of DATA from its own thread; the future ends when the send does. */
    private static CompletableFuture<Void> sending(AcornStream stream, int bytes) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                stream.send(new byte[bytes]);
                done.complete(null);
            } catch (IOException e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void onAPausedLink_onlyDataSendersWait_andFrameOrderIsKept() throws Exception {
        PausableTransport link = new PausableTransport();
        AcornStream busy = acceptedOn(link, 1);
        AcornStream other = acceptedOn(link, 3);
        busy.onData((bytes, stderr) -> {
        });
        agentSends(new Frame(FrameType.DATA, 1, new byte[4]));
        link.pause();
        CompletableFuture<Void> data = sending(busy, 8);
        Thread.sleep(100);

        // Each of these is called from an SSH I/O thread, or could be.
        busy.winch(80, 24);
        busy.signal("INT");
        busy.consumed(4);
        connection.openStream(new Messages.OpenTcp("h", 1));
        busy.closeWrite();
        busy.close();
        other.close();

        assertThat(data).isNotDone();
        link.resume();
        data.get(5, TimeUnit.SECONDS);
        connection.flush();
        assertThat(link.sent).filteredOn(f -> f.streamId() == 1).extracting(Frame::type).containsExactly(
                FrameType.OPEN_EXEC, FrameType.DATA, FrameType.WINCH, FrameType.SIGNAL, FrameType.WINDOW,
                FrameType.CLOSE_WRITE, FrameType.CLOSE);
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void closingAPausedLink_releasesDataSenders_andClosesTheTransport() throws Exception {
        PausableTransport link = new PausableTransport();
        AcornStream first = acceptedOn(link, 1);
        AcornStream second = acceptedOn(link, 3);
        link.pause();
        CompletableFuture<Void> inFlight = sending(first, 8);
        CompletableFuture<Void> queued = sending(second, 8);
        Thread.sleep(100);

        connection.close();

        assertThatThrownBy(() -> inFlight.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(ExecutionException.class);
        assertThatThrownBy(() -> queued.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(ExecutionException.class);
        assertThat(link.closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aBacklogPastTheLimit_dropsTheConnection() throws Exception {
        PausableTransport link = new PausableTransport();
        acceptedOn(link, 1);
        link.pause();
        String command = "x".repeat(60_000);

        for (int i = 0; i <= AcornConnection.MAX_QUEUED_CONTROL_BYTES / command.length() + 2; i++) {
            connection.openStream(new Messages.OpenExec(command, Map.of(), ""));
        }

        assertThat(link.closed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(connection.isClosed()).isTrue();
    }

    /** Queues {@code frames} OPEN_EXEC frames of about 60 kB each on a link that takes nothing. */
    private PausableTransport backlogOnAPausedLink(int maxQueuedControlBytes, int frames) throws Exception {
        PausableTransport link = new PausableTransport();
        connection = new AcornConnection(groveId, link, () -> {
        }, () -> {
        }, maxQueuedControlBytes);
        connection.start();
        handshake();
        connection.flush();
        link.pause();
        String command = "x".repeat(60_000);
        for (int i = 0; i < frames; i++) {
            connection.openStream(new Messages.OpenExec(command, Map.of(), ""));
        }
        return link;
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aBacklogPastAConfiguredLimit_dropsTheConnection() throws Exception {
        // Past 64 KiB, far short of the 4 MiB default.
        PausableTransport link = backlogOnAPausedLink(64 << 10, 5);

        assertThat(link.closed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(connection.isClosed()).isTrue();
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aBacklogWithinARaisedLimit_keepsTheConnection() throws Exception {
        // 100 frames of 60 kB is about 6 MB, past the 4 MiB default.
        PausableTransport link = backlogOnAPausedLink(64 << 20, 100);

        assertThat(link.closed.await(500, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(connection.isClosed()).isFalse();
    }

    @Test
    void emptyDataAndRepeatedStatusFramesAreNotQueued() throws Exception {
        newConnection();
        handshake();
        var opening = connection.openStream(new Messages.OpenExec("cat", Map.of(), ""));
        agentSends(new Frame(FrameType.OPEN_OK, 1, new byte[0]));
        AcornStream stream = opening.get(5, TimeUnit.SECONDS);
        // No handlers yet, as with a consumer that is not keeping up: whatever is kept, queues.
        for (int i = 0; i < 1000; i++) {
            agentSends(new Frame(FrameType.DATA, 1, new byte[0]));
            agentSends(new Frame(FrameType.STDERR, 1, new byte[0]));
            agentSends(new Frame(FrameType.EXIT, 1, new Messages.Exit(i).encode()));
            agentSends(new Frame(FrameType.CLOSE_WRITE, 1, new byte[0]));
        }

        List<Object> delivered = new ArrayList<>();
        stream.onData((bytes, stderr) -> delivered.add("data"));
        stream.onExit(delivered::add);
        stream.onCloseWrite(() -> delivered.add("eof"));

        assertThat(delivered).containsExactly(0L, "eof");
    }

    @Test
    void openStreamsPerConnectionAreCapped() throws Exception {
        newConnection();
        handshake();
        List<CompletableFuture<AcornStream>> open = new ArrayList<>();
        for (int i = 0; i < 256; i++) {
            open.add(connection.openStream(new Messages.OpenExec("cat", Map.of(), "")));
        }
        assertThat(open).noneMatch(CompletableFuture::isDone);

        var refused = connection.openStream(new Messages.OpenExec("cat", Map.of(), ""));

        assertThat(refused).isCompletedExceptionally();
        assertThatThrownBy(refused::join).hasMessageContaining("too many open acorn streams");
        assertThat(connection.isClosed()).isFalse();
        agentSends(new Frame(FrameType.CLOSE, 1, new byte[0]));
        assertThat(connection.openStream(new Messages.OpenExec("cat", Map.of(), ""))).isNotDone();
    }
}
