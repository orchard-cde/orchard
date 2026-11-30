package dev.orchard.vine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Executes commands on a remote target (VM) over SSH.
 * Shared utility for any component that needs to run remote commands.
 */
class SshExecutor implements CommandRunner {

    private static final Logger log = LoggerFactory.getLogger(SshExecutor.class);
    private static final long DEFAULT_TIMEOUT_SECONDS = 60;

    private final String host;
    private final int port;
    private final UUID targetId;
    private final ProcessExecution execution;

    SshExecutor(String host, int port, UUID targetId) {
        this.host = host;
        this.port = port;
        this.targetId = targetId;
        this.execution = new ProcessExecution("SSH command on target " + targetId);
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

    /**
     * Executes a command on the remote target via SSH and returns stdout.
     *
     * @param command the command to execute remotely
     * @return the standard output from the command
     * @throws IOException if the command exits with a non-zero code or an I/O error occurs
     * @throws InterruptedException if the current thread is interrupted while waiting
     */
    public String execute(String command) throws IOException, InterruptedException {
        return execute(command, DEFAULT_TIMEOUT_SECONDS);
    }

    @Override
    public String execute(String command, long timeoutSeconds) throws IOException, InterruptedException {
        return execution.run(process(command), command, null, timeoutSeconds);
    }

    @Override
    public String execute(String command, byte[] stdin, long timeoutSeconds) throws IOException, InterruptedException {
        return execution.run(process(command), command, Objects.requireNonNull(stdin, "stdin"), timeoutSeconds);
    }

    @Override
    public void executeStreaming(String command, Consumer<String> lineConsumer, long timeoutSeconds)
            throws IOException, InterruptedException {
        execution.stream(process(command), command, lineConsumer, timeoutSeconds);
    }

    private ProcessBuilder process(String command) {
        return new ProcessBuilder(buildSshCommand(command));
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
            .identityKey(resolveSshKeyPath())
            .remoteCommand(remoteCommand)
            .build();
    }

    static Path resolveSshKeyPath() {
        String keyPath = System.getProperty("orchard.ssh.key-path");
        if (keyPath != null && !keyPath.isBlank()) {
            return Path.of(keyPath);
        }
        return Path.of(System.getProperty("user.home"), ".ssh", "orchard_ed25519");
    }

    /**
     * Reads a file from the remote target via SSH. Returns empty if the file does not exist.
     *
     * @param remotePath the absolute path of the file on the remote target
     * @return the file contents, or empty if the file does not exist
     */
    public Optional<String> readFile(String remotePath) {
        try {
            String content = execute("cat " + remotePath + " 2>/dev/null");
            if (content.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(content);
        } catch (IOException | InterruptedException e) {
            log.debug("File not found or unreadable on target {}: {}", targetId, remotePath);
            return Optional.empty();
        }
    }
}
