package dev.orchard.vine;

import dev.orchard.core.ShellQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * Runs commands in a pod as the pod's own user, under {@code timeout} so that a command which overruns
 * is killed in the pod, with the processes it started. The image must provide GNU coreutils'
 * {@code timeout}, or BusyBox's and {@code setsid}.
 *
 * <p>Unlike a local process, a command that exits 0 without reading all of its stdin is not detected.
 * A streaming consumer that throws drops the connection; the command may run on in the pod until its
 * timeout.
 */
public final class PodCommandRunner extends ProcessCommandRunner {

    private static final Logger log = LoggerFactory.getLogger(PodCommandRunner.class);
    private static final int TIMEOUT_EXIT_CODE = 124;
    /** A command that ignored SIGTERM was killed; so was one the kernel chose to reclaim memory from. */
    private static final int KILLED_EXIT_CODE = 137;
    /** BusyBox's timeout ends with the SIGTERM it sent rather than {@link #TIMEOUT_EXIT_CODE}. */
    private static final int TERMINATED_EXIT_CODE = 143;
    /** How long past the in-pod timeout to wait for the server before giving up on it. */
    private static final long SERVER_GRACE_SECONDS = 5;
    private static final int STDERR_CAPTURE_CAP_CHARS = 64 * 1024;
    /** A command and what it prints may both be a repository's, so what is kept of it is bounded. */
    private static final int STDOUT_CAPTURE_CAP_BYTES = 16 * 1024 * 1024;

    /** The pod for one command, asked for anew by each. */
    @FunctionalInterface
    public interface Target {
        PodExec exec() throws IOException;
    }

    private final Target target;

    public PodCommandRunner(PodExec exec) {
        this(() -> exec);
    }

    public PodCommandRunner(Target target) {
        super("Pod command");
        this.target = target;
    }

    @Override
    protected Process start(String command, byte[] stdin, long timeoutSeconds) throws IOException {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("timeoutSeconds must be positive: " + timeoutSeconds);
        }
        long started = System.nanoTime();
        List<String> argv = argv(command, stdin, timeoutSeconds);
        return new PodProcess(target.exec().open(argv, stdin != null, false), timeoutSeconds, started);
    }

    @Override
    protected InputStream bufferedStdout(Process process) {
        return ((PodProcess) process).cappedStdout();
    }

    /** Keeps the end of a long stderr, where the error usually is. */
    @Override
    protected void drainStderr(InputStream in, StringBuffer sink) {
        // Not by lines: output need not have any.
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] chunk = new char[8192];
            int read;
            while ((read = reader.read(chunk)) != -1) {
                sink.append(chunk, 0, read);
                // Trimmed in bulk, so that a long output is not shifted once for every chunk.
                if (sink.length() > 2 * STDERR_CAPTURE_CAP_CHARS) {
                    sink.delete(0, sink.length() - STDERR_CAPTURE_CAP_CHARS);
                }
            }
        } catch (IOException e) {
            log.debug("Pod command output reader hit IO error: {}", e.getMessage());
        }
        sink.delete(0, Math.max(0, sink.length() - STDERR_CAPTURE_CAP_CHARS));
    }

    @Override
    protected int exitValue(Process process, String command) throws IOException {
        PodProcess pod = (PodProcess) process;
        if (pod.overflowed) {
            throw new IOException("Pod command wrote more than " + STDOUT_CAPTURE_CAP_BYTES / (1024 * 1024)
                + " MiB to standard output: " + command);
        }
        int exitCode;
        try {
            exitCode = pod.exitValue();
        } catch (CompletionException e) {
            throw new IOException("Pod command failed: " + command + " - " + e.getCause().getMessage(),
                e.getCause());
        }
        boolean limitElapsed = System.nanoTime() - pod.started >= TimeUnit.SECONDS.toNanos(pod.timeoutSeconds);
        boolean signalled = exitCode == KILLED_EXIT_CODE || exitCode == TERMINATED_EXIT_CODE;
        if (exitCode == TIMEOUT_EXIT_CODE || signalled && limitElapsed) {
            throw new IOException("Pod command timed out after " + pod.timeoutSeconds + "s: " + command);
        }
        return exitCode;
    }

    /**
     * Runs script {@code $2} under a limit of {@code $1} seconds, then kills whatever of it is left.
     * {@code timeout} leads a process group of its own, so its pid names everything the script started,
     * bar what detached with {@code setsid}. Its own {@code -k} is not enough: it exits as soon as the
     * script's shell dies, leaving descendants that ignore SIGTERM. A shell starts a background job
     * reading {@code /dev/null} and, in BusyBox, ignoring SIGINT and SIGQUIT, hence the handover of
     * stdin and the reset of those signals.
     *
     * <p>An {@code env} that cannot reset signals, BusyBox's among them, leaves them ignored, and
     * {@code setsid} then makes the process group, which BusyBox's {@code timeout} does not.
     */
    private static final String WATCHDOG = """
        exec 3<&0
        if env --default-signal=INT,QUIT true 2>/dev/null; then
            reaper=coreutils
            env --default-signal=INT,QUIT timeout -k 2 "$1" /bin/sh -c "$2" <&3 3<&- &
        else
            reaper=other
            setsid timeout -k 2 "$1" /bin/sh -c "$2" <&3 3<&- &
        fi
        group=$!
        wait "$group"
        status=$?
        case $status:$reaper in 124:*|137:*|143:other) kill -s KILL -- "-$group" 2>/dev/null ;; esac
        exit "$status"
        """;

    private static List<String> argv(String command, byte[] stdin, long timeoutSeconds) {
        String script = stdin == null ? command : readingFromPipe(command, stdin.length);
        return List.of("/bin/sh", "-c", WATCHDOG, "orchard-exec", Long.toString(timeoutSeconds), script);
    }

    /**
     * This runner does not close the exec's standard input ({@code v5.channel.k8s.io} can, see
     * {@link PodExec}), so the command reads a pipe that {@code head -c} ends after {@code length}
     * bytes. Whatever the command leaves unread is then discarded: the
     * server holds back the exit status while enough input is still undelivered.
     */
    private static String readingFromPipe(String command, int length) {
        return "head -c " + length + " | { /bin/sh -c " + ShellQuote.quote(command)
            + "; status=$?; cat >/dev/null; exit $status; }";
    }

    /** A pod exec as the {@link Process} the base class runs. */
    private static final class PodProcess extends Process {

        private final PodExec.Session session;
        private final long timeoutSeconds;
        private final long started;
        private volatile boolean overflowed;

        PodProcess(PodExec.Session session, long timeoutSeconds, long started) {
            this.session = session;
            this.timeoutSeconds = timeoutSeconds;
            this.started = started;
        }

        /** Gives up, and drops the connection, once there is more than the cap. */
        InputStream cappedStdout() {
            return new FilterInputStream(session.stdout()) {
                private long count;

                @Override
                public int read(byte[] bytes, int offset, int length) throws IOException {
                    int read = super.read(bytes, offset, length);
                    if (read > 0 && (count += read) > STDOUT_CAPTURE_CAP_BYTES) {
                        overflowed = true;
                        session.close();
                        throw new IOException("Pod command output is over its limit");
                    }
                    return read;
                }
            };
        }

        /** Closing it does nothing: see {@link PodCommandRunner#readingFromPipe}. */
        @Override
        public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    session.stdin().write(b);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    session.stdin().write(bytes, offset, length);
                }
            };
        }

        @Override
        public InputStream getInputStream() {
            return session.stdout();
        }

        @Override
        public InputStream getErrorStream() {
            return session.stderr();
        }

        /** True once the exec has a status or has failed; {@link #exitValue()} says which. */
        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            try {
                session.exitCode().get(unit.toSeconds(timeout) + SERVER_GRACE_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                return false;
            } catch (ExecutionException e) {
                return true;
            }
            return true;
        }

        @Override
        public int waitFor() {
            return exitValue();
        }

        @Override
        public int exitValue() {
            return session.exitCode().join();
        }

        @Override
        public void destroy() {
            session.close();
        }

        /** The default would throw: there is no local process. */
        @Override
        public Stream<ProcessHandle> descendants() {
            return Stream.empty();
        }
    }
}
