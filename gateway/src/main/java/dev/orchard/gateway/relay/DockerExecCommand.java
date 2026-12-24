package dev.orchard.gateway.relay;

import dev.orchard.gateway.api.GatewayRoute;
import dev.orchard.vine.ContainerExec;
import org.apache.sshd.server.command.AbstractCommandSupport;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * A shell/exec channel that runs {@code <runtime> exec} in the route's container. Refuses sftp and a
 * route without a runtime; subclasses carry the argv to the engine.
 */
abstract class DockerExecCommand extends AbstractCommandSupport {

    static final String SFTP_REFUSED = "sftp is not available for container groves";

    final GatewayRoute route;
    private final RelayCommand.Mode mode;
    private final String command;

    DockerExecCommand(GatewayRoute route, RelayCommand.Mode mode, String command) {
        super(command, null);
        this.route = route;
        this.mode = mode;
        this.command = command;
    }

    @Override
    public void run() {
        if (mode == RelayCommand.Mode.SUBSYSTEM) {
            writeError(SFTP_REFUSED);
            onExit(1);
            return;
        }
        if (route.runtime() == null) {
            writeError("container route for grove " + route.groveId() + " has no runtime");
            onExit(255);
            return;
        }
        exec();
    }

    /** Starts the process and sees the channel through to its exit. */
    abstract void exec();

    /**
     * @param term              the client's terminal type, or null when it asked for no PTY
     * @param tty               whether to pass {@code -t}
     * @param loginWithoutTty   passed to {@link ContainerExec#loginShell} for a shell channel
     */
    final List<String> dockerExecArgv(String term, boolean tty, boolean loginWithoutTty) {
        ContainerExec exec = ContainerExec.of(route.runtime().cli(), route.containerId())
                .interactive(true, tty);
        if (term != null) {
            exec = exec.env("TERM", term);
        }
        exec = exec.user(route.user()).workdir(route.workspaceFolder());
        return mode == RelayCommand.Mode.EXEC ? exec.shell(command).argv() : exec.loginShell(loginWithoutTty).argv();
    }

    final void writeError(String message) {
        try {
            OutputStream err = getErrorStream();
            err.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            err.flush();
        } catch (IOException e) {
            log.debug("Could not write to stderr: {}", e.toString());
        }
    }
}
