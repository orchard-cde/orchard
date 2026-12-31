package dev.orchard.gateway.relay;

import dev.orchard.core.model.GatewayRoute;
import dev.orchard.core.model.RouteConnectionDetails.Pod;
import dev.orchard.vine.ContainerExec;
import dev.orchard.vine.PodExec;
import dev.orchard.vine.PodRef;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.AbstractCommandSupport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

/**
 * Shell/exec channel for a pod grove: runs {@link ContainerExec#ENTER} in the pod over the
 * Kubernetes exec API. The argv reaches the pod without passing through a shell, so the
 * client's command arrives at {@code /bin/sh -c} unaltered. A PTY request gets
 * a TTY that follows the client's window size. There is no time limit, no sftp subsystem and no
 * port forwarding.
 *
 * <p>The API server reports no exit status while input is undelivered, so without a PTY the gateway
 * does not wait for it: the command runs under a wrapper that writes an end marker, carrying its
 * status, after the command's output on stdout and on stderr. The session ends once both markers
 * have arrived, dropping whatever input is unread. What a process the command left in the
 * background writes after that is not delivered. A stream that ends without a marker (the wrapper
 * was killed, the exec failed) leaves the status to the API server. With a PTY the status always
 * comes from the API server.
 *
 * <p>Closing the channel drops the exec connection; a process in the pod that does not notice keeps
 * running.
 */
public class PodExecCommand extends AbstractCommandSupport {

    /** Runs the arguments after the first, then marks the end of both streams with the first. */
    private static final String WRAPPER = """
        nonce=$1
        shift
        "$@"
        status=$?
        printf '\\036orchard-exit:%s:%d\\036' "$nonce" "$status"
        printf '\\036orchard-exit:%s:%d\\036' "$nonce" "$status" >&2
        exit "$status"
        """;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** Asked when the command runs; a gateway with no usable cluster configuration fails there. */
    private final Function<PodRef, PodExec> execs;
    /** Makes this session's end marker one that the command's output does not hold by chance. */
    private final String nonce;

    private final Object lock = new Object();
    private PodExec.Session session;
    private boolean destroyed;
    /** Why some of the process's output never reached the client; null while all of it has. */
    private volatile String lost;
    private volatile boolean ptyRequested;

    private final GatewayRoute route;
    private final Pod pod;
    private final RelayCommand.Mode mode;
    private final String command;

    PodExecCommand(GatewayRoute route, Pod pod, RelayCommand.Mode mode, String command,
                   Function<PodRef, PodExec> execs) {
        super(command, null);
        this.route = route;
        this.pod = pod;
        this.mode = mode;
        this.command = command;
        this.execs = execs;
        byte[] random = new byte[16];
        RANDOM.nextBytes(random);
        this.nonce = HexFormat.of().formatHex(random);
    }

    @Override
    public void start(ChannelSession channel, Environment env) throws IOException {
        // SSH sends any pty-req before the exec or shell request that starts the command.
        ptyRequested = channel instanceof PtyAwareChannelSession session && session.ptyRequested();
        super.start(channel, env);
    }

    @Override
    public void run() {
        if (mode == RelayCommand.Mode.SUBSYSTEM) {
            writeError("sftp is not available for container groves");
            onExit(1);
            return;
        }
        exec();
    }

    protected void exec() {
        if (pod.namespace() == null || pod.podName() == null) {
            writeError("pod route for grove " + route.groveId() + " names no pod");
            onExit(255);
            return;
        }
        Environment env = getEnvironment();
        // Null means no PTY. The TERM variable alone does not say: a client can set it without asking
        // for a terminal.
        String term = ptyRequested ? env.getEnv().getOrDefault(Environment.ENV_TERM, "") : null;
        PodExec.Session started;
        try {
            started = execs.apply(new PodRef(pod.namespace(), pod.podName()))
                    .open(argv(term), true, term != null);
        } catch (IOException | RuntimeException e) {
            log.warn("Pod exec failed to start: {}", e.toString());
            writeError("failed to start the shell: " + e.getMessage());
            onExit(255);
            return;
        }
        synchronized (lock) {
            if (destroyed) {
                started.close();
                return;
            }
            session = started;
        }
        try (started) {
            relay(started, env, term != null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void relay(PodExec.Session started, Environment env, boolean tty) throws InterruptedException {
        if (tty) {
            env.addSignalListener((channel, signal) -> resize(started, env), Signal.WINCH);
            resize(started, env);
        }
        Thread.ofVirtual().name("pod-exec-in").start(() -> forwardInput(getInputStream(), started.stdin()));
        CompletableFuture<Integer> outMarked = new CompletableFuture<>();
        CompletableFuture<Integer> errMarked = new CompletableFuture<>();
        Thread outPump = Thread.ofVirtual().name("pod-exec-out")
                .start(() -> copy(started, started.stdout(), getOutputStream(), tty, outMarked));
        Thread errPump = Thread.ofVirtual().name("pod-exec-err")
                .start(() -> copy(started, started.stderr(), getErrorStream(), tty, errMarked));

        int exit;
        String failure = null;
        try {
            Integer out = outMarked.get();
            Integer err = errMarked.get();
            if (out != null && err != null) {
                exit = out;
                // Everything before the markers has been written; this also ends the pumps.
                started.close();
            } else {
                exit = started.exitCode().get();
            }
        } catch (ExecutionException e) {
            exit = 255;
            failure = e.getCause().getMessage();
        }
        outPump.join();
        errPump.join();
        if (lost != null) {
            log.warn("Pod exec output was lost: {}", lost);
            writeError("output was lost: " + lost);
            exit = 255;
        } else if (failure != null) {
            log.warn("Pod exec ended without an exit status: {}", failure);
            writeError(failure);
        }
        close(getOutputStream());
        close(getErrorStream());
        onExit(exit);
    }

    @Override
    public void destroy(ChannelSession channel) throws Exception {
        stop();
        super.destroy(channel);
    }

    /** Ends what {@link #exec} started, and keeps a start still in flight from outliving the channel. */
    protected void stop() {
        PodExec.Session running;
        synchronized (lock) {
            destroyed = true;
            running = session;
        }
        if (running != null) {
            running.close();
        }
    }

    protected List<String> argv(String term) {
        List<String> argv = new ArrayList<>();
        if (term == null) {
            argv.addAll(List.of("/bin/sh", "-c", WRAPPER, "orchard-exec", nonce));
        }
        argv.addAll(execArgv(term));
        return argv;
    }

    /** The enter-script argv for this pod's user, workspace and terminal, as the old shared base built it. */
    private List<String> execArgv(String term) {
        ContainerExec exec = ContainerExec.inPod().interactive(true, term != null);
        if (term != null) {
            exec = exec.env("TERM", term);
        }
        exec = exec.user(pod.user()).workdir(pod.workspaceFolder());
        return mode == RelayCommand.Mode.EXEC ? exec.shell(command).argv() : exec.loginShell(false).argv();
    }

    /** Writes one line to the client's stderr; used for failures before any session exists. */
    protected final void writeError(String message) {
        try {
            OutputStream err = getErrorStream();
            err.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            err.flush();
        } catch (IOException e) {
            log.debug("Could not write to stderr: {}", e.toString());
        }
    }

    private static void resize(PodExec.Session started, Environment env) {
        try {
            String columns = env.getEnv().get(Environment.ENV_COLUMNS);
            String lines = env.getEnv().get(Environment.ENV_LINES);
            if (columns != null && lines != null) {
                started.resize(Integer.parseInt(columns), Integer.parseInt(lines));
            }
        } catch (NumberFormatException e) {
            // a client that sends no usable size keeps the default
        }
    }

    /** Ends the remote input when the client ends its own. */
    private void forwardInput(InputStream client, OutputStream remote) {
        byte[] buffer = new byte[8192];
        try {
            int n;
            while ((n = client.read(buffer)) >= 0) {
                remote.write(buffer, 0, n);
                remote.flush();
            }
            remote.close();
        } catch (IOException e) {
            // the process exited or the channel closed; the exit status or destroy ends the rest
            log.debug("Stopped forwarding input: {}", e.toString());
        }
    }

    /**
     * Copies one output stream to the client. Without a PTY, completes {@code marked} with the
     * status in the stream's end marker once all that came before it is written, and goes on
     * reading, since both streams share the connection. Completes it with null when the stream ends
     * without a marker.
     */
    private void copy(PodExec.Session started, InputStream remote, OutputStream client, boolean tty,
                      CompletableFuture<Integer> marked) {
        EndMarker marker = tty ? null : new EndMarker(nonce);
        byte[] buffer = new byte[8192];
        try (remote) {
            int n;
            while ((n = remote.read(buffer)) >= 0) {
                byte[] output = marker == null ? Arrays.copyOf(buffer, n) : marker.take(buffer, n);
                if (!send(started, client, output)) {
                    return;
                }
                if (marker != null && marker.status != null) {
                    marked.complete(marker.status);
                }
            }
        } catch (IOException e) {
            // the exec connection failed or was closed, which the exit status reports
            log.debug("Stopped reading output: {}", e.toString());
        } finally {
            if (marker != null && lost == null) {
                // the start of a marker that never came: it was output
                send(started, client, marker.held);
            }
            marked.complete(null);
        }
    }

    /** A client that cannot be written to ends the session: left open, it would go silent. */
    private boolean send(PodExec.Session started, OutputStream client, byte[] output) {
        if (output.length == 0) {
            return true;
        }
        try {
            client.write(output);
            client.flush();
            return true;
        } catch (IOException e) {
            lost = e.getMessage();
            started.close();
            return false;
        }
    }

    private void close(OutputStream out) {
        try {
            out.close();
        } catch (IOException e) {
            log.debug("Could not close a channel stream: {}", e.toString());
        }
    }

    /**
     * Finds the wrapper's end marker, {@code RS orchard-exit:<nonce>:<status> RS}, in one stream,
     * holding back only bytes that may be the start of it.
     */
    private static final class EndMarker {

        private static final byte RS = 0x1e;
        private static final int NONE = -1;
        private static final int PARTIAL = -2;

        private final byte[] head;
        /** Bytes that may be the start of the marker; no output once it has been found. */
        private byte[] held = new byte[0];
        /** The status the marker carried; null until it has been found. */
        private Integer status;

        EndMarker(String nonce) {
            head = ("\u001eorchard-exit:" + nonce + ":").getBytes(StandardCharsets.US_ASCII);
        }

        /** Takes the next bytes of the stream and returns those now known to be output. */
        byte[] take(byte[] bytes, int length) {
            if (status != null) {
                return new byte[0];
            }
            byte[] data = Arrays.copyOf(held, held.length + length);
            System.arraycopy(bytes, 0, data, held.length, length);
            held = new byte[0];
            for (int at = 0; at < data.length; at++) {
                int found = data[at] == RS ? markerAt(data, at) : NONE;
                if (found == NONE) {
                    continue;
                }
                if (found == PARTIAL) {
                    held = Arrays.copyOfRange(data, at, data.length);
                } else {
                    status = found;
                }
                return Arrays.copyOf(data, at);
            }
            return data;
        }

        /** The marker's status, {@link #NONE}, or {@link #PARTIAL} when {@code data} ends inside it. */
        private int markerAt(byte[] data, int at) {
            int i = at;
            for (byte expected : head) {
                if (i == data.length) {
                    return PARTIAL;
                }
                if (data[i++] != expected) {
                    return NONE;
                }
            }
            int value = 0;
            for (int digits = 0; i < data.length; digits++, i++) {
                if (data[i] == RS) {
                    return digits > 0 ? value : NONE;
                }
                if (digits == 3 || data[i] < '0' || data[i] > '9') {
                    return NONE;
                }
                value = value * 10 + data[i] - '0';
            }
            return PARTIAL;
        }
    }
}
