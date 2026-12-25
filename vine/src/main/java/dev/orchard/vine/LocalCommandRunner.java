package dev.orchard.vine;

import java.io.IOException;
import java.util.Map;

/**
 * Runs commands on the trellis host itself through {@code /bin/sh -c}. A descendant that detaches from
 * the shell before it exits is not killed on timeout or interrupt.
 */
public final class LocalCommandRunner extends ProcessCommandRunner {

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
    protected Process start(String command, byte[] stdin, long timeoutSeconds) throws IOException {
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", command);
        builder.environment().putAll(extraEnv);
        return builder.start();
    }
}
