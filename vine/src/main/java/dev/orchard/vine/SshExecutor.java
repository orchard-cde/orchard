package dev.orchard.vine;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/**
 * Executes commands on a remote target (VM) over SSH.
 * Shared utility for any component that needs to run remote commands.
 */
class SshExecutor extends ProcessCommandRunner {

    private final String host;
    private final int port;
    private final UUID targetId;
    private final Path sshKeyPath;

    SshExecutor(String host, int port, UUID targetId, Path sshKeyPath) {
        super("SSH command on target " + targetId);
        this.host = host;
        this.port = port;
        this.targetId = targetId;
        this.sshKeyPath = sshKeyPath;
    }

    String host() {
        return host;
    }

    int port() {
        return port;
    }

    UUID targetId() {
        return targetId;
    }

    @Override
    protected Process start(String command, byte[] stdin, long timeoutSeconds) throws IOException {
        return new ProcessBuilder(buildSshCommand(command)).start();
    }

    /**
     * Builds the {@code ssh} argv used by both blocking and streaming execution paths via the
     * shared {@link SshCommandBuilder} (the single source of truth for connection and liveness
     * options — see that class for the {@code ServerAlive*} liveness semantics).
     *
     * <p>Package-private rather than private so {@code SshExecutorCommandTest} can assert the
     * argv without spinning up a real ssh process.
     */
    List<String> buildSshCommand(String remoteCommand) {
        return new SshCommandBuilder()
            .host(host)
            .port(port)
            .identityKey(sshKeyPath)
            .remoteCommand(remoteCommand)
            .build();
    }
}
