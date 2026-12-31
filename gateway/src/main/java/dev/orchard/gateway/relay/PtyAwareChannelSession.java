package dev.orchard.gateway.relay;

import org.apache.sshd.common.channel.PtyMode;
import org.apache.sshd.common.channel.RequestHandler;
import org.apache.sshd.server.channel.ChannelSession;

import java.io.IOException;
import java.util.Map;

/**
 * A session channel that remembers whether the client sent {@code pty-req}. MINA only records
 * one as the TERM, COLUMNS and LINES environment variables and the PTY modes: a client can set
 * the variables itself with {@code env} requests, and a {@code pty-req} may carry no modes.
 */
public class PtyAwareChannelSession extends ChannelSession {

    private volatile boolean ptyRequested;

    public boolean ptyRequested() {
        return ptyRequested;
    }

    @Override
    protected RequestHandler.Result handlePtyReqParsed(
            String term, int columns, int rows, int width, int height, Map<PtyMode, Integer> modes)
            throws IOException {
        ptyRequested = true;
        return super.handlePtyReqParsed(term, columns, rows, width, height, modes);
    }
}
