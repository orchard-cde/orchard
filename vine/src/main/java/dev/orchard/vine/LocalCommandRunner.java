package dev.orchard.vine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/**
 * Runs commands on the trellis host itself through {@code /bin/sh -c}. A descendant that detaches from
 * the shell before it exits is not killed on timeout or interrupt.
 */
public final class LocalCommandRunner extends ProcessCommandRunner {

    private static final Logger log = LoggerFactory.getLogger(LocalCommandRunner.class);

    private final Map<String, String> extraEnv;

    public LocalCommandRunner() {
        this(Map.of());
    }

    /** Runs every command with {@code extraEnv} added to the inherited environment, overriding same-named entries. */
    public LocalCommandRunner(Map<String, String> extraEnv) {
        super("Local command");
        this.extraEnv = Map.copyOf(extraEnv);
    }

    @Override
    protected ProcessBuilder process(String command) {
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", command);
        builder.environment().putAll(extraEnv);
        return builder;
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
}
