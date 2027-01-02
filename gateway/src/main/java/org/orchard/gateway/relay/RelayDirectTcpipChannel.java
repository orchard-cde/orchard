package org.orchard.gateway.relay;

import org.orchard.core.model.GatewayRoute;
import org.orchard.core.model.RouteConnectionDetails.Container;
import org.orchard.core.model.RouteConnectionDetails.Pod;
import org.orchard.core.model.RouteConnectionDetails.Vm;
import org.orchard.gateway.acorn.AcornRegistry;
import org.orchard.gateway.acorn.AcornStream;
import org.orchard.gateway.acorn.protocol.Messages;
import org.orchard.gateway.auth.KeyAuthenticator;
import org.apache.sshd.client.channel.ChannelDirectTcpip;
import org.apache.sshd.client.future.DefaultOpenFuture;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.Closeable;
import org.apache.sshd.common.future.CloseFuture;
import org.apache.sshd.common.future.DefaultCloseFuture;
import org.apache.sshd.common.future.SshFutureListener;
import org.apache.sshd.common.SshConstants;
import org.apache.sshd.common.channel.ChannelAsyncOutputStream;
import org.apache.sshd.common.channel.LocalWindow;
import org.apache.sshd.common.channel.StreamingChannel;
import org.apache.sshd.common.util.buffer.Buffer;
import org.apache.sshd.common.util.buffer.ByteArrayBuffer;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.apache.sshd.server.channel.AbstractServerChannel;
import org.apache.sshd.server.session.ServerSession;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Server-side direct-tcpip channel. On a VM route it tunnels the forward through the relay
 * client session (client -> gateway -> seedling -> target), parsing the target the same way
 * TcpipServerChannel.doInit does; the gateway never opens TCP itself - instead a client-side
 * ChannelDirectTcpip is opened on the gateway->seedling session and bytes are pumped between
 * the two channels. On a container route the target is dialled by the grove's acorn daemon
 * instead: an {@code OPEN_TCP} stream on its gateway connection (the originator is ignored,
 * as acorn has no use for it). Each direction has its own thread, so neither the connection's
 * reader nor an SSH I/O thread ever waits on the other end: acorn budget is returned only after
 * the client has taken a chunk, and SSH window only after the chunk has been sent to the agent.
 */
public class RelayDirectTcpipChannel extends AbstractServerChannel {

    private final SeedlingRelay relay;
    private final AcornRegistry acorn;
    private SshdSocketAddress target;
    private SshdSocketAddress originator;
    private ChannelAsyncOutputStream out;
    private ChannelDirectTcpip tunnel;
    /** Longer than the agent's 10 s dial timeout, so its own error arrives first. */
    Duration openTimeout = Duration.ofSeconds(15);
    /** How long a closing channel may still take to hand queued client bytes to the agent. */
    private static final Duration FLUSH_TIMEOUT = Duration.ofSeconds(10);

    private enum End { EOF, CLOSED }

    /** Agent output for the client: {@code byte[]} or {@link End}. Bounded by the acorn window. */
    private final BlockingQueue<Object> toClient = new LinkedBlockingQueue<>();
    /** Client input for the agent: {@code byte[]} or {@link End}. Bounded by the SSH window. */
    private final BlockingQueue<Object> toAgent = new LinkedBlockingQueue<>();
    private volatile CompletableFuture<AcornStream> pendingOpen;
    private volatile AcornStream acornStream;
    private volatile Thread toClientThread;
    private volatile Thread toAgentThread;

    /** Closes the acorn stream, if any, with the channel; tunnel/out ride the builder as before. */
    private final Closeable acornCloser = new Closeable() {
        private final DefaultCloseFuture future = new DefaultCloseFuture(this, null);

        @Override
        public CloseFuture close(boolean force) {
            closeAcorn(force);
            future.setClosed();
            return future;
        }

        @Override
        public void addCloseFutureListener(SshFutureListener<CloseFuture> listener) {
            future.addListener(listener);
        }

        @Override
        public void removeCloseFutureListener(SshFutureListener<CloseFuture> listener) {
            future.removeListener(listener);
        }

        @Override
        public boolean isClosed() {
            return future.isClosed();
        }

        @Override
        public boolean isClosing() {
            return future.isClosed();
        }
    };

    public RelayDirectTcpipChannel(SeedlingRelay relay, AcornRegistry acorn) {
        super("direct-tcpip", Collections.emptyList(), null);
        this.relay = relay;
        this.acorn = acorn;
    }

    @Override
    protected OpenFuture doInit(Buffer buffer) {
        // Same wire layout as TcpipServerChannel.doInit (verified against 2.19.0):
        String hostToConnect = buffer.getString();
        int portToConnect = buffer.getInt();
        String originatorIp = buffer.getString();
        int originatorPort = buffer.getInt();
        this.target = new SshdSocketAddress(hostToConnect, portToConnect);
        this.originator = new SshdSocketAddress(originatorIp, originatorPort);

        OpenFuture f = new DefaultOpenFuture(this, this);
        try {
            this.out = new ChannelAsyncOutputStream(this, SshConstants.SSH_MSG_CHANNEL_DATA);

            ServerSession serverSession = (ServerSession) getSession();
            GatewayRoute route = serverSession.getAttribute(KeyAuthenticator.ROUTE_KEY);
            switch (route.details()) {
                case Vm _ -> {
                    // tunnel opened below
                }
                case Container _ -> {
                    initAcorn(f, route);
                    return f;
                }
                case Pod _ -> throw new UnsupportedOperationException(
                        "port forwarding is not available for pod groves");
            }
            Vm vm = (Vm) route.details();
            ClientSession client = relay.relaySession(serverSession, vm);
            // ChannelDirectTcpip's constructor takes only (SshdSocketAddress, SshdSocketAddress)
            // - no ClientSession parameter. The channel is registered on that session via
            // ClientSession.createDirectTcpipChannel, then opened explicitly below.
            tunnel = client.createDirectTcpipChannel(originator, target);
            tunnel.setStreaming(StreamingChannel.Streaming.Sync);
            tunnel.open().addListener(future -> {
                if (future.isOpened()) {
                    signalChannelOpenSuccess();
                    f.setOpened();
                    startTunnelReader();
                } else {
                    signalChannelOpenFailure(future.getException());
                    f.setException(future.getException());
                    close(true);
                }
            });
        } catch (Exception e) {
            f.setException(e);
            close(true);
        }
        return f;
    }

    /**
     * Opens the forward as an acorn TCP stream on the grove's connection. The open completes
     * asynchronously (the channel confirmation goes out from whichever thread the daemon's
     * OPEN_OK lands on); an open that is not answered in time is cancelled on the agent.
     */
    private void initAcorn(OpenFuture f, GatewayRoute route) {
        Messages.OpenTcp open = new Messages.OpenTcp(target.getHostName(), target.getPort());
        CompletableFuture<AcornStream> pending = acorn.open(route.groveId(), open);
        pendingOpen = pending;
        pending.orTimeout(openTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .whenComplete((stream, error) -> {
                    if (error != null) {
                        Throwable cause = rootCause(error);
                        f.setException(cause);
                        if (!(cause instanceof CancellationException)) {
                            signalChannelOpenFailure(cause);
                            close(true);
                        }
                        return;
                    }
                    if (isClosing() || isClosed()) {
                        stream.close();
                        return;
                    }
                    serveAcorn(f, stream);
                });
    }

    private void serveAcorn(OpenFuture f, AcornStream stream) {
        acornStream = stream;
        toAgentThread = Thread.ofVirtual().name("acorn-tcpip-up").start(() -> pumpToAgent(stream));
        // The handlers only queue: they run on the connection's one reader thread.
        stream.onData((bytes, stderr) -> toClient.add(bytes));
        stream.onCloseWrite(() -> toClient.add(End.EOF));
        // A forward has no exit status, but an unhandled event holds back all later ones.
        stream.onExit(status -> {
        });
        stream.onClose(() -> toClient.add(End.CLOSED));
        stream.onError(cause -> close(true));
        signalChannelOpenSuccess();
        f.setOpened();
        // Only now may channel data be written: it must follow the confirmation.
        toClientThread = Thread.ofVirtual().name("acorn-tcpip-down").start(() -> pumpToClient(stream));
    }

    private void pumpToClient(AcornStream stream) {
        try {
            while (true) {
                Object next = toClient.take();
                if (next == End.CLOSED) {
                    close(false);
                    return;
                }
                if (next == End.EOF) {
                    sendEof();
                    continue;
                }
                byte[] bytes = (byte[]) next;
                // verify() waits for this packet to drain before the next one is written.
                out.writeBuffer(new ByteArrayBuffer(Arrays.copyOf(bytes, bytes.length))).verify();
                stream.consumed(bytes.length);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            close(true);
        }
    }

    private void pumpToAgent(AcornStream stream) {
        try {
            boolean ended = false;
            while (true) {
                Object next = toAgent.take();
                if (next == End.CLOSED) {
                    stream.close();
                    return;
                }
                if (next == End.EOF) {
                    stream.closeWrite();
                    continue;
                }
                byte[] bytes = (byte[]) next;
                if (!ended) {
                    try {
                        stream.send(bytes);
                    } catch (IOException e) {
                        // The stream is over; its close or error event ends the channel.
                        ended = true;
                    }
                }
                releaseWindow(bytes.length);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("direct-tcpip to {} failed", target, e);
            close(true);
        }
    }

    /** Releases the stream; a graceful close first lets queued client bytes reach the agent. */
    private void closeAcorn(boolean force) {
        CompletableFuture<AcornStream> pending = pendingOpen;
        if (pending != null) {
            pending.cancel(false);
        }
        AcornStream stream = acornStream;
        if (stream != null) {
            if (force) {
                stream.close();
                interrupt(toAgentThread);
            } else {
                toAgent.add(End.CLOSED);
                CompletableFuture.delayedExecutor(FLUSH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS,
                        Thread::startVirtualThread).execute(stream::close);
            }
        }
        interrupt(toClientThread);
    }

    private static void interrupt(Thread thread) {
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
    }

    private Throwable rootCause(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof TimeoutException) {
            return new IllegalStateException(
                    "timed out opening a connection to " + target.getHostName() + ":" + target.getPort());
        }
        return cause;
    }

    @Override
    public void handleEof() throws IOException {
        super.handleEof();
        if (acornStream != null) {
            toAgent.add(End.EOF);
        }
    }

    private void startTunnelReader() {
        // Bytes arriving from the target (via the relay) go back to the SSH client
        // through the server channel's ChannelAsyncOutputStream. getInvertedOut() is the
        // InputStream side of the tunnel channel (bytes the target sent back).
        //
        // writeBuffer() is async and retains its buffer until the write drains, so each
        // chunk gets its own copy (the shared read buffer would otherwise be overwritten
        // by the next read before the write finished draining it). verify() blocks this
        // reader thread until that write completes before the next read is issued, which
        // both caps in-flight writes at one (ChannelAsyncOutputStream throws
        // WritePendingException on a second concurrent write) and surfaces write failures
        // here instead of letting them vanish into a discarded listener.
        Thread.ofVirtual().name("relay-tcpip-in").start(() -> {
            try {
                InputStream in = tunnel.getInvertedOut();
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    // The 1-arg constructor wraps the copy read-only (rpos=0, wpos=length):
                    // writeBuffer() sends buffer.available() bytes, so a writable/empty
                    // buffer (the 4-arg ctor's readOnly=false, e.g. `new ByteArrayBuffer(buf, 0,
                    // n, false)`) would report zero available bytes and silently no-op.
                    ByteArrayBuffer packet = new ByteArrayBuffer(Arrays.copyOf(buf, n));
                    out.writeBuffer(packet).verify();
                }
            } catch (Exception e) {
                close(false);
            }
        });
    }

    @Override
    protected void doWriteData(byte[] data, int off, long len) throws IOException {
        // Bytes from the SSH client -> relay channel -> seedling -> target.
        // getInvertedIn() is the OutputStream side of the tunnel channel (bytes to send).
        if (acornStream != null) {
            // The caller reuses its buffer; the window is released once this has been sent.
            toAgent.add(Arrays.copyOfRange(data, off, off + (int) len));
            return;
        }
        if (tunnel != null) {
            var outStream = tunnel.getInvertedIn();
            outStream.write(data, off, (int) len);
            outStream.flush();
        }
        releaseWindow(len);
    }

    /**
     * AbstractChannel.handleData() already consumed the local window for this packet before
     * calling us; mirror TcpipServerChannel's ChannelToPortHandler.checkWindow() and replenish
     * it once the bytes are forwarded, or the client -> gateway window only ever shrinks and
     * the forward stalls once it hits zero (~2MB default).
     */
    private void releaseWindow(long len) throws IOException {
        LocalWindow localWindow = getLocalWindow();
        if (localWindow.isOpen()) {
            localWindow.release(len);
        }
    }

    @Override
    protected void doWriteExtendedData(byte[] data, int off, long len) throws IOException {
        throw new UnsupportedOperationException("direct-tcpip channel does not support extended data");
    }

    @Override
    public void handleWindowAdjust(Buffer buffer) throws IOException {
        super.handleWindowAdjust(buffer);
        if (out != null) {
            out.onWindowExpanded();
        }
    }

    @Override
    protected Closeable getInnerCloseable() {
        // acorn first: a client that has stopped reading must not delay releasing the stream.
        return builder()
                .close(acornCloser)
                .close(out)
                .close(super.getInnerCloseable())
                .close(tunnel)
                .build();
    }
}
