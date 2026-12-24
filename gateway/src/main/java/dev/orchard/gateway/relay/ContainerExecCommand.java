package dev.orchard.gateway.relay;

import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.gateway.api.GatewayRoute;
import dev.orchard.gateway.api.RouteConnectionDetails.Container;
import dev.orchard.gateway.api.RouteConnectionDetails.ExecTarget;
import dev.orchard.vine.ContainerCommandRunner;
import dev.orchard.vine.ContainerExec;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.AbstractCommandSupport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Shell/exec channel for a container grove: runs {@code <runtime> exec -i [-t] ... <containerId> /bin/sh}
 * on the gateway host and pumps stdin, stdout and stderr through it, exiting with the process's code once
 * all output has been delivered. The argv goes straight to the launcher, never through a host shell, so
 * the client's command reaches the container's {@code /bin/sh -c} unaltered. Closing the channel kills the
 * process and its descendants. The process reaches the route's engine URL through {@link ContainerCommandRunner}'s
 * engine variables, or the gateway's own environment when the route has none.
 *
 * <p>There is no window-change propagation, no sftp subsystem and no port forwarding for container
 * groves. Docker refuses {@code -t} when its stdin is a pipe, so docker shells run {@code /bin/sh -il}
 * without a TTY: no line editing or curses apps. Podman accepts {@code -t} and gets a real PTY.
 *
 * <p>A subclass that runs the exec elsewhere overrides {@link #exec}, {@link #argv} and {@link #stop};
 * sftp and an engine route without a runtime are refused before {@link #exec} is reached.
 */
public class ContainerExecCommand extends AbstractCommandSupport {

    static final String SFTP_REFUSED = "sftp is not available for container groves";

    protected final GatewayRoute route;
    private final ExecTarget target;
    private final RelayCommand.Mode mode;
    private final String command;

    /** Both null in a subclass that starts no local process. */
    private final Container container;
    private final ProcessLauncher launcher;

    private final Object lock = new Object();
    private Process process;
    private boolean destroyed;

    public ContainerExecCommand(GatewayRoute route, Container container, RelayCommand.Mode mode, String command,
                                ProcessLauncher launcher) {
        super(command, null);
        this.route = route;
        this.target = container;
        this.mode = mode;
        this.command = command;
        this.container = container;
        this.launcher = launcher;
    }

    /** For a subclass that starts no local process. */
    protected ContainerExecCommand(GatewayRoute route, ExecTarget target, RelayCommand.Mode mode, String command) {
        super(command, null);
        this.route = route;
        this.target = target;
        this.mode = mode;
        this.command = command;
        this.container = null;
        this.launcher = null;
    }

    @Override
    public void run() {
        if (mode == RelayCommand.Mode.SUBSYSTEM) {
            writeError(SFTP_REFUSED);
            onExit(1);
            return;
        }
        if (target instanceof Container && target.runtime() == null) {
            writeError("container route for grove " + route.groveId() + " has no runtime");
            onExit(255);
            return;
        }
        exec();
    }

    /** Starts the process and sees the channel through to its exit. */
    protected void exec() {
        Process started;
        try {
            started = launcher.launch(argv(ptyTerm()), new ContainerCommandRunner(container.engineUrl()).engineEnv());
        } catch (IOException | RuntimeException e) {
            log.warn("Container exec failed to start: {}", e.toString());
            writeError("failed to start " + container.runtime().cli() + " exec: " + e.getMessage());
            onExit(255);
            return;
        }
        synchronized (lock) {
            if (destroyed) {
                kill(started);
                return;
            }
            process = started;
        }

        Thread.ofVirtual().name("container-exec-in").start(() -> pump(getInputStream(), started.getOutputStream()));
        Thread outPump = Thread.ofVirtual().name("container-exec-out")
                .start(() -> pump(started.getInputStream(), getOutputStream()));
        Thread errPump = Thread.ofVirtual().name("container-exec-err")
                .start(() -> pump(started.getErrorStream(), getErrorStream()));
        try {
            int exit = started.waitFor();
            outPump.join();
            errPump.join();
            onExit(exit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            kill(started);
        }
    }

    @Override
    public void destroy(ChannelSession channel) throws Exception {
        stop();
        super.destroy(channel);
    }

    /** Ends what {@link #exec} started, and keeps a start still in flight from outliving the channel. */
    protected void stop() {
        Process running;
        synchronized (lock) {
            destroyed = true;
            running = process;
        }
        if (running != null) {
            kill(running);
        }
    }

    /** @param term the client's terminal type, or null when it asked for no PTY */
    protected List<String> argv(String term) {
        boolean podman = container.runtime() == ContainerRuntime.PODMAN;
        return execArgv(term, term != null && podman, !podman);
    }

    /**
     * @param term              the client's terminal type, or null when it asked for no PTY
     * @param tty               whether to pass {@code -t}
     * @param loginWithoutTty   passed to {@link ContainerExec#loginShell} for a shell channel
     */
    protected final List<String> execArgv(String term, boolean tty, boolean loginWithoutTty) {
        ContainerExec exec = target.runtime() == null ? ContainerExec.inPod()
                : ContainerExec.of(target.runtime().cli(), target.containerId()).interactive(true, tty);
        if (term != null) {
            exec = exec.env("TERM", term);
        }
        exec = exec.user(target.user()).workdir(target.workspaceFolder());
        return mode == RelayCommand.Mode.EXEC ? exec.shell(command).argv() : exec.loginShell(loginWithoutTty).argv();
    }

    protected final void writeError(String message) {
        try {
            OutputStream err = getErrorStream();
            err.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            err.flush();
        } catch (IOException e) {
            log.debug("Could not write to stderr: {}", e.toString());
        }
    }

    /** MINA records a pty-req as the {@code TERM} environment variable; absent means no PTY was requested. */
    private String ptyTerm() {
        Environment env = getEnvironment();
        return env == null ? null : env.getEnv().get(Environment.ENV_TERM);
    }

    private static void kill(Process process) {
        List<ProcessHandle> descendants;
        try {
            descendants = process.descendants().toList();
        } catch (UnsupportedOperationException e) {
            descendants = List.of();
        }
        process.destroyForcibly();
        descendants.forEach(ProcessHandle::destroyForcibly);
    }

    private static void pump(InputStream in, OutputStream out) {
        byte[] buffer = new byte[8192];
        try (in; out) {
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
                out.flush();
            }
        } catch (IOException e) {
            // one side closed; process exit or channel close ends the rest
        }
    }
}
