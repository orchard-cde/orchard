package dev.orchard.gateway.relay;

import dev.orchard.gateway.api.GatewayRoute;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;

/**
 * Shell/exec channel for a pod grove: runs {@code docker exec} in the pod, as user {@code orchard},
 * over the Kubernetes exec API. The argv reaches the pod without passing through a shell, so the
 * client's command arrives at the container's {@code /bin/sh -c} unaltered. A PTY request gets
 * {@code -t} and follows the client's window size. There is no time limit, no sftp subsystem and no
 * port forwarding.
 *
 * <p>Closing the channel drops the exec connection; a process in the pod that does not notice keeps
 * running.
 */
public class PodExecCommand extends AbstractCommandSupport {

    /**
     * Runs {@code "$@"}, then takes whatever input it left unread, until the client pauses or ends
     * it. The API server reports no exit status while input is undelivered, so a command that exits
     * early would otherwise hang its session.
     */
    static final String DRAIN = """
        "$@"
        status=$?
        while [ "$(timeout 0.2 head -c 1048576 | wc -c)" -gt 0 ]; do :; done
        exit "$status"
        """;

    private static final List<String> AS_ORCHARD = List.of(
        "setpriv", "--reuid=orchard", "--regid=orchard", "--init-groups", "env", "HOME=/home/orchard");

    private final GatewayRoute route;
    private final RelayCommand.Mode mode;
    private final String command;
    private final PodExecOpener opener;

    private final Object lock = new Object();
    private PodExec.Session session;
    private boolean destroyed;
    /** Why some of the process's output never reached the client; null while all of it has. */
    private volatile String lost;

    PodExecCommand(GatewayRoute route, RelayCommand.Mode mode, String command, PodExecOpener opener) {
        super(command, null);
        this.route = route;
        this.mode = mode;
        this.command = command;
        this.opener = opener;
    }

    @Override
    public void run() {
        if (mode == RelayCommand.Mode.SUBSYSTEM) {
            writeError(ContainerExecCommand.SFTP_REFUSED);
            onExit(1);
            return;
        }
        if (route.runtime() == null) {
            writeError("container route for grove " + route.groveId() + " has no runtime");
            onExit(255);
            return;
        }
        Environment env = getEnvironment();
        // MINA records a pty-req as the TERM environment variable; absent means no PTY was requested.
        String term = env.getEnv().get(Environment.ENV_TERM);
        PodExec.Session started;
        try {
            started = opener.open(new PodRef(route.namespace(), route.podName()), argv(term), true, term != null);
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
        Thread outPump = Thread.ofVirtual().name("pod-exec-out")
                .start(() -> copy(started, started.stdout(), getOutputStream()));
        Thread errPump = Thread.ofVirtual().name("pod-exec-err")
                .start(() -> copy(started, started.stderr(), getErrorStream()));

        int exit;
        String failure = null;
        try {
            exit = started.exitCode().get();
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
        PodExec.Session running;
        synchronized (lock) {
            destroyed = true;
            running = session;
        }
        if (running != null) {
            running.close();
        }
        super.destroy(channel);
    }

    private List<String> argv(String term) {
        ContainerExec exec = ContainerExec.of(route.runtime().cli(), route.containerId())
                .interactive(true, term != null);
        if (term != null) {
            exec = exec.env("TERM", term);
        }
        exec = exec.user(route.user()).workdir(route.workspaceFolder());

        List<String> argv = new ArrayList<>(AS_ORCHARD);
        if (term == null) {
            argv.addAll(List.of("/bin/sh", "-c", DRAIN, "orchard-exec"));
        }
        argv.addAll(mode == RelayCommand.Mode.EXEC ? exec.shell(command).argv() : exec.loginShell(false).argv());
        return argv;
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

    /** A client that cannot be written to ends the session: left open, it would go silent. */
    private void copy(PodExec.Session started, InputStream remote, OutputStream client) {
        byte[] buffer = new byte[8192];
        try (remote) {
            int n;
            while ((n = remote.read(buffer)) >= 0) {
                try {
                    client.write(buffer, 0, n);
                    client.flush();
                } catch (IOException e) {
                    lost = e.getMessage();
                    started.close();
                    return;
                }
            }
        } catch (IOException e) {
            // the exec connection failed or was closed, which the exit status reports
            log.debug("Stopped reading output: {}", e.toString());
        }
    }

    private void close(OutputStream out) {
        try {
            out.close();
        } catch (IOException e) {
            log.debug("Could not close a channel stream: {}", e.toString());
        }
    }

    private void writeError(String message) {
        try {
            OutputStream err = getErrorStream();
            err.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            err.flush();
        } catch (IOException e) {
            log.debug("Could not write to stderr: {}", e.toString());
        }
    }
}
