package dev.orchard.vine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link CommandRunner} that runs each command as a child process: feeds its stdin, drains its
 * stdout and stderr, enforces the timeout, and turns the outcome into a result or an
 * {@link IOException}. Subclasses say how to build the process and what messages call it.
 *
 * <p>Each pipe has its own virtual thread. Reading stdout or stderr only after the child exits
 * deadlocks any child that writes more than the OS pipe buffer, and writing stdin from the caller's
 * thread would block once the child stops reading, so the caller could never reach its timeout and
 * kill the child.
 */
public abstract class ProcessCommandRunner implements CommandRunner {

    private static final Logger log = LoggerFactory.getLogger(ProcessCommandRunner.class);
    private static final long DEFAULT_TIMEOUT_SECONDS = 60;
    private static final long GRACE_MS = 2_000L;
    private static final int STDERR_CAPTURE_CAP_BYTES = 64 * 1024;

    private final String label;

    /** @param label what messages call the command, such as {@code Local command} */
    protected ProcessCommandRunner(String label) {
        this.label = label;
    }

    /**
     * The file's content as {@code runner} reads it with {@code cat}; empty when the file is empty or
     * cannot be read. {@code where} completes the debug message.
     */
    static Optional<String> catFile(CommandRunner runner, String path, Logger log, String where) {
        try {
            String content = runner.execute("cat " + ShellQuote.quote(path) + " 2>/dev/null");
            return content.isEmpty() ? Optional.empty() : Optional.of(content);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.debug("File not found or unreadable {}: {}", where, path);
            return Optional.empty();
        }
    }

    /** The process that runs {@code command}; stdin, stdout and stderr are left as pipes. */
    protected abstract ProcessBuilder process(String command);

    @Override
    public String execute(String command) throws IOException, InterruptedException {
        return execute(command, DEFAULT_TIMEOUT_SECONDS);
    }

    @Override
    public String execute(String command, long timeoutSeconds) throws IOException, InterruptedException {
        return run(command, null, timeoutSeconds);
    }

    @Override
    public String execute(String command, byte[] stdin, long timeoutSeconds) throws IOException, InterruptedException {
        return run(command, Objects.requireNonNull(stdin, "stdin"), timeoutSeconds);
    }

    private String run(String command, byte[] stdin, long timeoutSeconds) throws IOException, InterruptedException {
        log.debug("Executing {}: {}", label, command);
        Process process = process(command).start();
        Feed feed = stdin == null ? null : new Feed(process, stdin);
        StringBuffer stdout = new StringBuffer();
        StringBuffer stderr = new StringBuffer();
        Thread stdoutReader = drainer("stdout", process.getInputStream(), stdout, Integer.MAX_VALUE);
        Thread stderrReader = drainer("stderr", process.getErrorStream(), stderr, STDERR_CAPTURE_CAP_BYTES);

        awaitExit(process, timeoutSeconds, command, stdoutReader, stderrReader);
        int exitCode = process.exitValue();
        if (feed != null) {
            feed.check(exitCode, command);
        }
        if (exitCode != 0) {
            throw failure(exitCode, command, stderr);
        }
        return stdout.toString();
    }

    /** Hands each stdout line to {@code lineConsumer} as it arrives; a consumer that throws kills the child. */
    @Override
    public void executeStreaming(String command, Consumer<String> lineConsumer, long timeoutSeconds)
        throws IOException, InterruptedException {
        log.debug("Streaming {}: {}", label, command);
        Process process = process(command).start();
        AtomicReference<Throwable> consumerFailure = new AtomicReference<>();
        Thread stdoutReader = Thread.ofVirtual().name("exec-stdout").start(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    try {
                        lineConsumer.accept(line);
                    } catch (Throwable t) {
                        consumerFailure.set(t);
                        destroyTree(process);
                        return;
                    }
                }
            } catch (IOException e) {
                log.warn("{} stdout reader hit IO error: {}", label, e.getMessage());
            }
        });
        StringBuffer stderr = new StringBuffer();
        Thread stderrReader = drainer("stderr", process.getErrorStream(), stderr, STDERR_CAPTURE_CAP_BYTES);

        awaitExit(process, timeoutSeconds, command, stdoutReader, stderrReader);
        if (consumerFailure.get() != null) {
            throw new IOException("Streaming line consumer failed", consumerFailure.get());
        }
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            throw failure(exitCode, command, stderr);
        }
    }

    /**
     * Writes the child's stdin from its own thread and judges the write only once the child has
     * exited. Judged early, a child that failed before reading would report "broken pipe" instead of
     * its own exit code and stderr. A child that exits 0 without consuming its input is still an
     * error: it returned success without receiving what it was meant to write.
     */
    private static final class Feed {

        private final Thread thread;
        private final AtomicReference<IOException> failure = new AtomicReference<>();

        Feed(Process process, byte[] stdin) {
            thread = Thread.ofVirtual().name("exec-stdin").start(() -> {
                try (OutputStream out = process.getOutputStream()) {
                    out.write(stdin);
                } catch (IOException e) {
                    failure.set(e);
                }
            });
        }

        void check(int exitCode, String command) throws IOException, InterruptedException {
            thread.join(GRACE_MS);
            if (exitCode == 0 && failure.get() != null) {
                throw new IOException("stdin feed failed (child exited 0 without consuming its input): " + command);
            }
        }
    }

    private Thread drainer(String name, InputStream in, StringBuffer sink, int capBytes) {
        return Thread.ofVirtual().name("exec-" + name).start(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sink.length() < capBytes) {
                        sink.append(line).append("\n");
                    }
                }
            } catch (IOException e) {
                log.warn("{} {} reader hit IO error: {}", label, name, e.getMessage());
            }
        });
    }

    /**
     * Waits for exit, then gives the readers a bounded grace to drain. The process tree is destroyed
     * on timeout, interrupt, or any other abnormal exit; a grandchild that outlives the child and
     * holds a pipe open is abandoned after the grace rather than waited on.
     */
    private void awaitExit(Process process, long timeoutSeconds, String command,
                           Thread stdoutReader, Thread stderrReader) throws IOException, InterruptedException {
        boolean exited = false;
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                destroyTree(process);
                stdoutReader.join(GRACE_MS);
                stderrReader.join(GRACE_MS);
                throw new IOException(label + " timed out after " + timeoutSeconds + "s: " + command);
            }
            exited = true;
            stdoutReader.join(GRACE_MS);
            stderrReader.join(GRACE_MS);
            if (stdoutReader.isAlive() || stderrReader.isAlive()) {
                destroyTree(process);
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            }
        } finally {
            if (!exited) {
                destroyTree(process);
            }
        }
    }

    private static void destroyTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // best effort: releasing a reader stuck on an inherited pipe
        }
    }

    private IOException failure(int exitCode, String command, StringBuffer stderr) {
        String tail = stderr.toString().trim();
        log.error("{} failed (exit {}): {} - stderr: {}", label, exitCode, command, tail);
        return new IOException(label + " failed with exit code " + exitCode + ": " + command
            + (tail.isEmpty() ? "" : " - " + tail));
    }
}
