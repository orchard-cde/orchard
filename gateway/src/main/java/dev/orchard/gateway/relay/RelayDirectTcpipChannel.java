package dev.orchard.gateway.relay;

import dev.orchard.core.model.GatewayRoute;
import dev.orchard.core.model.RouteConnectionDetails.Container;
import dev.orchard.core.model.RouteConnectionDetails.Pod;
import dev.orchard.core.model.RouteConnectionDetails.Vm;
import dev.orchard.gateway.acorn.AcornRegistry;
import dev.orchard.gateway.acorn.AcornStream;
import dev.orchard.gateway.acorn.protocol.Messages;
import dev.orchard.gateway.auth.KeyAuthenticator;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Server-side direct-tcpip channel. On a VM route it tunnels the forward through the relay
 * client session (client -> gateway -> seedling -> target), parsing the target the same way
 * TcpipServerChannel.doInit does; the gateway never opens TCP itself - instead a client-side
 * ChannelDirectTcpip is opened on the gateway->seedling session and bytes are pumped between
 * the two channels. On a container route the target is dialled by the grove's acorn daemon
 * instead: an {@code OPEN_TCP} stream on its gateway connection (the originator is ignored,
 * as acorn has no use for it), with bytes pumped between the SSH channel and the stream and
 * acorn budget returned only after the client has taken each chunk.
 */
public class RelayDirectTcpipChannel extends AbstractServerChannel {

    private final SeedlingRelay relay;
    private final AcornRegistry acorn;
    private SshdSocketAddress target;
    private SshdSocketAddress originator;
    private ChannelAsyncOutputStream out;
    private ChannelDirectTcpip tunnel;
    private volatile AcornStream acornStream;

    /** Closes the acorn stream, if any, with the channel; tunnel/out ride the builder as before. */
    private final Closeable acornCloser = new Closeable() {
        private final DefaultCloseFuture future = new DefaultCloseFuture(this, null);

        @Override
        public CloseFuture close(boolean force) {
            AcornStream stream = acornStream;
            if (stream != null) {
                stream.close();
            }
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
     * OPEN_OK lands on); a daemon that never answers fails the open within ten seconds.
     */
    private void initAcorn(OpenFuture f, GatewayRoute route) {
        Messages.OpenTcp open = new Messages.OpenTcp(target.getHostName(), target.getPort());
        acorn.open(route.groveId(), open)
                .orTimeout(10, TimeUnit.SECONDS)
                .whenComplete((stream, error) -> {
                    if (error != null) {
                        Throwable cause = rootCause(error);
                        signalChannelOpenFailure(cause);
                        f.setException(cause);
                        close(true);
                        return;
                    }
                    if (isClosed()) {
                        stream.close();
                        return;
                    }
                    acornStream = stream;
                    stream.onData((bytes, stderr) -> {
                        try {
                            // verify() waits for this packet to drain before the next chunk is
                            // read off the stream, and budget returns only once the client took it.
                            out.writeBuffer(new ByteArrayBuffer(Arrays.copyOf(bytes, bytes.length))).verify();
                            stream.consumed(bytes.length);
                        } catch (Exception e) {
                            close(true);
                        }
                    });
                    stream.onCloseWrite(() -> {
                        try {
                            sendEof();
                        } catch (IOException e) {
                            close(true);
                        }
                    });
                    stream.onError(cause -> close(true));
                    signalChannelOpenSuccess();
                    f.setOpened();
                });
    }

    private static Throwable rootCause(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof TimeoutException) {
            return new IllegalStateException("acorn is not connected");
        }
        return cause;
    }

    @Override
    public void handleEof() throws IOException {
        super.handleEof();
        AcornStream stream = acornStream;
        if (stream != null) {
            stream.closeWrite();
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
        AcornStream stream = acornStream;
        if (stream != null) {
            try {
                stream.send(data, off, (int) len);
            } catch (IOException e) {
                close(true);
                return;
            }
        } else if (tunnel != null) {
            var outStream = tunnel.getInvertedIn();
            outStream.write(data, off, (int) len);
            outStream.flush();
        }
        // AbstractChannel.handleData() already consumed the local window for this packet
        // before calling us; mirror TcpipServerChannel's ChannelToPortHandler.checkWindow()
        // and replenish it now that the bytes are forwarded, or the client -> gateway window
        // only ever shrinks and the forward stalls once it hits zero (~2MB default).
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
        return builder()
                .close(out)
                .close(super.getInnerCloseable())
                .close(tunnel)
                .close(acornCloser)
                .build();
    }
}
