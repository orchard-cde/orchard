package dev.orchard.gateway.relay;

import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.gateway.api.GatewayRoute;
import dev.orchard.gateway.api.RouteConnectionDetails.Container;
import dev.orchard.vine.ContainerCommandRunner;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.channel.ChannelSession;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
 */
public class ContainerExecCommand extends DockerExecCommand {

    private final ProcessLauncher launcher;

    private final Object lock = new Object();
    private Process process;
    private boolean destroyed;

    private final Container container;

    public ContainerExecCommand(GatewayRoute route, Container container, RelayCommand.Mode mode, String command,
                                ProcessLauncher launcher) {
        super(route, container, mode, command);
        this.container = container;
        this.launcher = launcher;
    }

    @Override
    void exec() {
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
        Process running;
        synchronized (lock) {
            destroyed = true;
            running = process;
        }
        if (running != null) {
            kill(running);
        }
        super.destroy(channel);
    }

    List<String> argv(String term) {
        boolean podman = container.runtime() == ContainerRuntime.PODMAN;
        return dockerExecArgv(term, term != null && podman, !podman);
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
