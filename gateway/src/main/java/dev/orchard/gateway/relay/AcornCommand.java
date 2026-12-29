package dev.orchard.gateway.relay;

import dev.orchard.core.model.GatewayRoute;
import dev.orchard.core.model.RouteConnectionDetails.Container;
import dev.orchard.gateway.acorn.AcornRegistry;
import dev.orchard.gateway.acorn.AcornStream;
import dev.orchard.gateway.acorn.protocol.Messages;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.AbstractCommandSupport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shell/exec/sftp channel for a container grove, served by the grove's acorn daemon as one
 * multiplexed stream. Client stdin becomes {@code DATA} and finally {@code CLOSE_WRITE} at
 * SSH EOF (output after that is still delivered); agent output becomes stdout/stderr; the
 * {@code EXIT} status becomes the channel's exit status once every byte before it has been
 * written to the client. Window changes and signals are forwarded as {@code WINCH} and
 * {@code SIGNAL} frames.
 *
 * <p>Agent output is handed to a writer thread through a queue, and stream budget is returned
 * ({@code consumed}) only after the SSH client has taken the bytes. A client that stops reading
 * therefore stalls this stream's writer — and with it only this stream's budget — while the
 * connection keeps serving the grove's other sessions. With no daemon connected the channel
 * fails with "acorn is not connected"; there is deliberately no fallback transport.
 */
public class AcornCommand extends AbstractCommandSupport {

    private static final long OPEN_TIMEOUT_SECONDS = 15;
    private static final int CHUNK = 32 * 1024;
    private static final int WRITE_CHUNK = 8192;

    private record Chunk(byte[] data, boolean stderr) {}

    private static final Chunk END_OF_OUTPUT = new Chunk(new byte[0], false);

    private final GatewayRoute route;
    private final Container container;
    private final AcornRegistry registry;
    private final RelayCommand.Mode mode;
    private final String command;

    private volatile AcornStream stream;
    private volatile Thread writerThread;
    private volatile boolean destroyed;

    public AcornCommand(GatewayRoute route, AcornRegistry registry, RelayCommand.Mode mode, String command) {
        super(command, null);
        this.route = Objects.requireNonNull(route);
        this.registry = Objects.requireNonNull(registry);
        this.mode = Objects.requireNonNull(mode);
        this.command = command;
        if (!(route.details() instanceof Container container)) {
            throw new IllegalArgumentException("acorn commands serve container routes only");
        }
        this.container = container;
    }

    @Override
    public void run() {
        // Registered before the stream opens so a window change racing the open is not lost;
        // the listener reads the stream field, which is set once the open completes.
        registerSignals();
        AcornStream opened;
        try {
            opened = registry.open(route.groveId(), openMessage()).get(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            onExit(255);
            return;
        } catch (ExecutionException | TimeoutException e) {
            String message = rootMessage(e);
            writeError(message);
            onExit(255);
            return;
        }
        if (destroyed) {
            opened.close();
            return;
        }
        stream = opened;
        serve(opened);
    }

    private void serve(AcornStream stream) {
        BlockingQueue<Chunk> queue = new LinkedBlockingQueue<>();
        AtomicLong exitStatus = new AtomicLong(-1);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        stream.onData((bytes, stderr) -> queue.offer(new Chunk(bytes, stderr)));
        stream.onExit(exitStatus::set);
        stream.onCloseWrite(() -> queue.offer(END_OF_OUTPUT));
        stream.onError(cause -> {
            failure.compareAndSet(null, cause);
            queue.offer(END_OF_OUTPUT);
        });

        InputStream clientIn = getInputStream();
        Thread inputPump = Thread.ofVirtual().name("acorn-in").start(() -> {
            byte[] buffer = new byte[CHUNK];
            try {
                int n;
                while ((n = clientIn.read(buffer)) >= 0) {
                    if (n > 0) {
                        stream.send(buffer, 0, n);
                    }
                }
                stream.closeWrite();
            } catch (IOException e) {
                stream.close();
            }
        });

        Thread writer = Thread.ofVirtual().name("acorn-out").start(() -> {
            try {
                while (true) {
                    Chunk chunk = queue.take();
                    if (chunk == END_OF_OUTPUT) {
                        break;
                    }
                    OutputStream out = chunk.stderr() ? getErrorStream() : getOutputStream();
                    // Write in packet-sized pieces, as the process pumps did: one large write
                    // can sit in ChannelOutputStream's buffer awaiting flush credit that a
                    // paused client never grants, instead of failing on the space timeout.
                    byte[] data = chunk.data();
                    for (int off = 0; off < data.length; off += WRITE_CHUNK) {
                        out.write(data, off, Math.min(WRITE_CHUNK, data.length - off));
                    }
                    out.flush();
                    stream.consumed(chunk.data().length);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                failure.compareAndSet(null, e);
                stream.close();
            }
        });
        writerThread = writer;

        try {
            writer.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stream.close();
            return;
        }
        Throwable cause = failure.get();
        if (cause != null && !destroyed) {
            writeError(cause.getMessage() == null ? "acorn stream failed" : cause.getMessage());
            closeChannelStreams();
            onExit(255);
            return;
        }
        long status = exitStatus.get();
        closeChannelStreams();
        onExit(status < 0 ? 0 : (int) Math.min(status, Integer.MAX_VALUE));
        // The input pump ends when MINA closes the channel streams after exit; do not join it here.
    }

    @Override
    public void destroy(ChannelSession channel) throws Exception {
        destroyed = true;
        AcornStream opened = stream;
        if (opened != null) {
            opened.close();
        }
        Thread writer = writerThread;
        if (writer != null) {
            writer.interrupt();
        }
        super.destroy(channel);
    }

    /**
     * Closes the command's stdout and stderr, which sends EOF after whatever is buffered.
     * Without this the channel never signals end-of-output to the client, however promptly
     * {@code onExit} is reported. A flush that times out against a paused client is logged
     * and swallowed: closing must not strand the exit status behind it.
     */
    private void closeChannelStreams() {
        for (OutputStream out : new OutputStream[]{getOutputStream(), getErrorStream()}) {
            try {
                out.close();
            } catch (IOException | RuntimeException e) {
                log.debug("Could not close a channel stream: {}", e.toString());
            }
        }
    }

    private void registerSignals() {
        Environment env = getEnvironment();
        if (env == null) {
            return;
        }
        env.addSignalListener((channel, signal) -> {
            AcornStream opened = stream;
            if (destroyed || opened == null || opened.isClosed()) {
                return;
            }
            AcornStream stream = opened;
            try {
                if (signal == Signal.WINCH) {
                    long cols = envSize(env, Environment.ENV_COLUMNS, 0);
                    long rows = envSize(env, Environment.ENV_LINES, 0);
                    if (cols > 0 && rows > 0) {
                        stream.winch(cols, rows);
                    }
                } else {
                    stream.signal(signal.name());
                }
            } catch (IOException ignored) {
                // The stream is going away; its error path reports the failure.
            }
        });
    }

    private Messages.Message openMessage() {
        Environment env = getEnvironment();
        Map<String, String> envVars = env == null ? Map.of() : new HashMap<>(env.getEnv());
        String cwd = container.workspaceFolder() == null ? "" : container.workspaceFolder();
        String userHint = container.user() == null ? "" : container.user();
        return switch (mode) {
            case SUBSYSTEM -> new Messages.OpenSftp();
            case EXEC -> new Messages.OpenExec(command == null ? "" : command, envVars, cwd);
            case SHELL -> {
                String term = env == null ? "" : envVars.getOrDefault(Environment.ENV_TERM, "");
                long cols = env == null ? 80 : envSize(env, Environment.ENV_COLUMNS, 80);
                long rows = env == null ? 24 : envSize(env, Environment.ENV_LINES, 24);
                yield new Messages.OpenShell(cols, rows, term, envVars, cwd, userHint, encodePtyModes(env));
            }
        };
    }

    /** SSH pty-mode encoding: {@code (mode code byte, u32 value)*} terminated by a zero byte. */
    private static byte[] encodePtyModes(Environment env) {
        if (env == null || env.getPtyModes() == null || env.getPtyModes().isEmpty()) {
            return new byte[]{0};
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (var entry : env.getPtyModes().entrySet()) {
            int code = entry.getKey().ordinal() + 1;
            int value = entry.getValue();
            out.write(code);
            out.write((value >>> 24) & 0xff);
            out.write((value >>> 16) & 0xff);
            out.write((value >>> 8) & 0xff);
            out.write(value & 0xff);
        }
        out.write(0);
        return out.toByteArray();
    }

    private static long envSize(Environment env, String name, long fallback) {
        String value = env.getEnv().get(name);
        if (value == null) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        if (cause instanceof TimeoutException) {
            return "acorn is not connected";
        }
        String message = cause.getMessage();
        return message == null || message.isBlank() ? "acorn is not connected" : message;
    }

    /** Writes one line to the client's stderr; used for failures before any stream exists. */
    void writeError(String message) {
        try {
            OutputStream err = getErrorStream();
            err.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            err.flush();
        } catch (IOException e) {
            log.debug("Could not write to stderr: {}", e.toString());
        }
    }
}
