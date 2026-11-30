package dev.orchard.vine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Runs commands on the trellis host itself through {@code /bin/sh -c}. A descendant that detaches from
 * the shell before it exits is not killed on timeout or interrupt.
 */
public final class LocalCommandRunner implements CommandRunner {

    private static final Logger log = LoggerFactory.getLogger(LocalCommandRunner.class);
    private static final long DEFAULT_TIMEOUT_SECONDS = 60;

    private final Map<String, String> extraEnv;
    private final ProcessExecution execution = new ProcessExecution("Local command");

    public LocalCommandRunner() {
        this(Map.of());
    }

    /** Runs every command with {@code extraEnv} added to the inherited environment, overriding same-named entries. */
    public LocalCommandRunner(Map<String, String> extraEnv) {
        this.extraEnv = Map.copyOf(extraEnv);
    }

    @Override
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

    @Override
    public Optional<String> readFile(String path) {
        try {
            String content = execute("cat " + ShellQuote.quote(path) + " 2>/dev/null");
            return content.isEmpty() ? Optional.empty() : Optional.of(content);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.debug("File not found or unreadable locally: {}", path);
            return Optional.empty();
        }
    }

    private ProcessBuilder process(String command) {
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", command);
        builder.environment().putAll(extraEnv);
        return builder;
    }
}
