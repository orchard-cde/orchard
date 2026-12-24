package dev.orchard.vine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Runs commands in a grove pod as user {@code orchard}, under GNU coreutils {@code timeout} so that a
 * command which overruns is killed in the pod, with the processes it started. The image must provide {@code setpriv} and that
 * {@code timeout}; BusyBox's reports a timeout differently and leaves children running.
 */
public final class PodCommandRunner implements CommandRunner {

    private static final Logger log = LoggerFactory.getLogger(PodCommandRunner.class);
    private static final long DEFAULT_TIMEOUT_SECONDS = 60;
    private static final int TIMEOUT_EXIT_CODE = 124;
    /** A command that ignored SIGTERM was killed; so was one the kernel chose to reclaim memory from. */
    private static final int KILLED_EXIT_CODE = 137;
    /** How long past the in-pod timeout to wait for the server before giving up on it. */
    private static final long SERVER_GRACE_SECONDS = 5;
    private static final long DRAIN_GRACE_MS = 2_000L;
    private static final int STDERR_CAPTURE_CAP_CHARS = 64 * 1024;

    private final PodExec exec;

    public PodCommandRunner(PodExec exec) {
        this.exec = exec;
    }

    @Override
    public String execute(String command) throws IOException, InterruptedException {
        return execute(command, DEFAULT_TIMEOUT_SECONDS);
    }

    @Override
    public String execute(String command, long timeoutSeconds) throws IOException, InterruptedException {
        return buffered(command, null, timeoutSeconds);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Unlike a local process, a command that exits 0 without reading all of {@code stdin} is not
     * detected.
     */
    @Override
    public String execute(String command, byte[] stdin, long timeoutSeconds) throws IOException, InterruptedException {
        return buffered(command, Objects.requireNonNull(stdin, "stdin"), timeoutSeconds);
    }

    private String buffered(String command, byte[] stdin, long timeoutSeconds)
        throws IOException, InterruptedException {
        StringBuffer stdout = new StringBuffer();
        run(command, stdin, timeoutSeconds, in -> drain(in, stdout, Integer.MAX_VALUE));
        return stdout.toString();
    }

    /**
     * {@inheritDoc}
     *
     * <p>A consumer that throws drops the connection; the command may run on in the pod until its
     * timeout.
     */
    @Override
    public void executeStreaming(String command, Consumer<String> lineConsumer, long timeoutSeconds)
        throws IOException, InterruptedException {
        AtomicReference<Throwable> consumerFailure = new AtomicReference<>();
        try {
            run(command, null, timeoutSeconds, in -> {
                try (BufferedReader reader = reader(in)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        try {
                            lineConsumer.accept(line);
                        } catch (Throwable t) {
                            consumerFailure.set(t);
                            return false;
                        }
                    }
                } catch (IOException e) {
                    log.debug("Pod command stdout reader hit IO error: {}", e.getMessage());
                }
                return true;
            });
        } catch (IOException e) {
            if (consumerFailure.get() == null) {
                throw e;
            }
        }
        if (consumerFailure.get() != null) {
            throw new IOException("Streaming line consumer failed", consumerFailure.get());
        }
    }

    @Override
    public Optional<String> readFile(String remotePath) {
        try {
            String content = execute("cat " + ShellQuote.quote(remotePath) + " 2>/dev/null");
            return content.isEmpty() ? Optional.empty() : Optional.of(content);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.debug("File not found or unreadable in pod: {}", remotePath);
            return Optional.empty();
        }
    }

    /** Consumes stdout; returning {@code false} abandons the command. */
    private interface StdoutSink {
        boolean consume(InputStream stdout);
    }

    private void run(String command, byte[] stdin, long timeoutSeconds, StdoutSink sink)
        throws IOException, InterruptedException {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("timeoutSeconds must be positive: " + timeoutSeconds);
        }
        log.debug("Executing Pod command: {}", command);
        long started = System.nanoTime();
        List<String> argv = argv(command, stdin, timeoutSeconds);
        StringBuffer stderr = new StringBuffer();
        try (PodExec.Session session = exec.open(argv, stdin != null, false)) {
            AtomicReference<Exception> feedFailure = new AtomicReference<>();
            if (stdin != null) {
                feed(session.stdin(), stdin, feedFailure);
            }
            Thread stdoutReader = Thread.ofVirtual().name("exec-stdout").start(() -> {
                if (!sink.consume(session.stdout())) {
                    session.close();
                }
            });
            Thread stderrReader = Thread.ofVirtual().name("exec-stderr")
                .start(() -> drain(session.stderr(), stderr, STDERR_CAPTURE_CAP_CHARS));

            int exitCode = awaitExit(session, timeoutSeconds, command);
            stdoutReader.join(DRAIN_GRACE_MS);
            stderrReader.join(DRAIN_GRACE_MS);
            boolean limitElapsed = System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(timeoutSeconds);
            if (exitCode == TIMEOUT_EXIT_CODE || exitCode == KILLED_EXIT_CODE && limitElapsed) {
                throw timedOut(timeoutSeconds, command);
            }
            if (exitCode != 0) {
                String tail = stderr.toString().trim();
                log.error("Pod command failed (exit {}): {} - stderr: {}", exitCode, command, tail);
                throw new IOException("Pod command failed with exit code " + exitCode + ": " + command
                    + (tail.isEmpty() ? "" : " - " + tail));
            }
            if (feedFailure.get() != null) {
                throw new IOException("stdin feed failed: " + command, feedFailure.get());
            }
        }
    }

    /**
     * Runs script {@code $2} under a limit of {@code $1} seconds, then kills whatever of it is left.
     * {@code timeout} leads a process group of its own, so its pid names everything the script started,
     * bar what detached with {@code setsid}. Its own {@code -k} is not enough: it exits as soon as the
     * script's shell dies, leaving descendants that ignore SIGTERM. A shell starts a background job
     * reading {@code /dev/null} and, in BusyBox, ignoring SIGINT and SIGQUIT, hence the handover of
     * stdin and the reset of those signals.
     */
    static final String WATCHDOG = """
        exec 3<&0
        env --default-signal=INT,QUIT timeout -k 2 "$1" /bin/sh -c "$2" <&3 3<&- &
        group=$!
        wait "$group"
        status=$?
        case $status in 124|137) kill -s KILL -- "-$group" 2>/dev/null ;; esac
        exit "$status"
        """;

    static List<String> argv(String command, byte[] stdin, long timeoutSeconds) {
        String script = stdin == null ? command : readingFromPipe(command, stdin.length);
        return List.of("setpriv", "--reuid=orchard", "--regid=orchard", "--init-groups",
            "env", "HOME=/home/orchard", "/bin/sh", "-c", WATCHDOG, "orchard-exec",
            Long.toString(timeoutSeconds), script);
    }

    /**
     * This runner does not close the exec's standard input ({@code v5.channel.k8s.io} can, see
     * {@link PodExec}), so the command reads a pipe that {@code head -c} ends after {@code length} bytes. Whatever the command leaves unread is then discarded: the
     * server holds back the exit status while enough input is still undelivered.
     */
    private static String readingFromPipe(String command, int length) {
        return "head -c " + length + " | { /bin/sh -c " + ShellQuote.quote(command)
            + "; status=$?; cat >/dev/null; exit $status; }";
    }

    /** Writes from its own thread, so a command that stops reading cannot keep the caller from its timeout. */
    private static void feed(OutputStream out, byte[] stdin, AtomicReference<Exception> failure) {
        Thread.ofVirtual().name("exec-stdin").start(() -> {
            try {
                out.write(stdin);
                out.flush();
            } catch (IOException | RuntimeException e) {
                failure.set(e);
            }
        });
    }

    private static int awaitExit(PodExec.Session session, long timeoutSeconds, String command)
        throws IOException, InterruptedException {
        try {
            return session.exitCode().get(timeoutSeconds + SERVER_GRACE_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw timedOut(timeoutSeconds, command);
        } catch (ExecutionException e) {
            throw new IOException("Pod command failed: " + command + " - " + e.getCause().getMessage(),
                e.getCause());
        }
    }

    private static IOException timedOut(long timeoutSeconds, String command) {
        return new IOException("Pod command timed out after " + timeoutSeconds + "s: " + command);
    }

    private static BufferedReader reader(InputStream in) {
        return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    }

    /** Reads to the end, keeping whole lines, or the part of one that still fits under {@code capChars}. */
    private static boolean drain(InputStream in, StringBuffer sink, int capChars) {
        try (BufferedReader reader = reader(in)) {
            String line;
            while ((line = reader.readLine()) != null) {
                int room = capChars - sink.length();
                if (room > 0) {
                    sink.append(line, 0, Math.min(line.length(), room)).append('\n');
                }
            }
        } catch (IOException e) {
            log.debug("Pod command output reader hit IO error: {}", e.getMessage());
        }
        return true;
    }
}
