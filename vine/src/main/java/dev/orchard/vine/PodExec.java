package dev.orchard.vine;

import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.ExecListener;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import io.fabric8.kubernetes.client.dsl.TtyExecErrorable;
import io.fabric8.kubernetes.client.dsl.TtyExecOutputErrorable;
import io.fabric8.kubernetes.client.dsl.TtyExecable;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** Starts processes in one pod over the Kubernetes exec API. */
public final class PodExec {

    private final KubernetesClient client;
    private final PodRef pod;

    public PodExec(KubernetesClient client, PodRef pod) {
        this.client = client;
        this.pod = pod;
    }

    /**
     * One running exec. {@code stdout} and {@code stderr} must both be read while the process runs:
     * they share a connection, so an unread stream eventually stalls the other and the exit status.
     * The status is also held back while much of the written input is left unread by an exited
     * process.
     */
    public interface Session extends AutoCloseable {

        /**
         * The process's standard input; flush to send. Closing it does not signal end of input to
         * the process. Discards everything if the session was opened without stdin.
         */
        OutputStream stdin();

        InputStream stdout();

        /** Empty under a tty, which merges stderr into stdout. */
        InputStream stderr();

        /**
         * Completes normally only with a status reported by the server; an API error, a stream
         * failure or a close before that completes it with an {@link IOException}.
         */
        CompletableFuture<Integer> exitCode();

        void resize(int columns, int rows);

        /** Drops the connection. The process in the pod is not guaranteed to stop. */
        @Override
        void close();
    }

    /**
     * Starts {@code argv} in the pod's default container. The arguments are sent in the request URL,
     * so secrets belong on stdin.
     *
     * @throws IOException if the exec cannot start
     */
    public Session open(List<String> argv, boolean stdin, boolean tty) throws IOException {
        AtomicReference<Status> status = new AtomicReference<>();
        ExecListener listener = new ExecListener() {
            @Override
            public void onExit(int code, Status reported) {
                status.set(reported);
            }

            @Override
            public void onClose(int code, String reason) {
                // the exit code future reports how the exec ended
            }
        };
        try {
            var container = client.pods().inNamespace(pod.namespace()).withName(pod.name());
            TtyExecOutputErrorable input = stdin ? container.redirectingInput() : container;
            TtyExecErrorable output = input.redirectingOutput();
            TtyExecable streams = tty ? output : output.redirectingError();
            ExecWatch watch = (tty ? streams.withTTY() : streams)
                .usingListener(listener)
                .exec(argv.toArray(String[]::new));
            return new WatchSession(watch, status);
        } catch (KubernetesClientException e) {
            throw new IOException("Pod exec could not start in " + pod.namespace() + "/" + pod.name()
                + ": " + e.getMessage(), e);
        }
    }

    private static final class WatchSession implements Session {

        private static final String CLOSED_EARLY = "Pod exec closed before reporting an exit status";

        private final ExecWatch watch;
        private final OutputStream stdin;
        private final InputStream stdout;
        private final InputStream stderr;
        private final CompletableFuture<Integer> exitCode = new CompletableFuture<>();

        WatchSession(ExecWatch watch, AtomicReference<Status> status) {
            this.watch = watch;
            this.stdin = watch.getInput() == null
                ? OutputStream.nullOutputStream() : watch.getInput();
            this.stdout = new ExecStream(watch.getOutput(), watch);
            this.stderr = watch.getError() == null
                ? InputStream.nullInputStream() : new ExecStream(watch.getError(), watch);
            watch.exitCode().whenComplete((code, failure) -> {
                if (failure != null) {
                    exitCode.completeExceptionally(
                        new IOException("Pod exec stream failed: " + failure.getMessage(), failure));
                } else if (code == null) {
                    exitCode.completeExceptionally(new IOException(CLOSED_EARLY));
                } else if (code < 0) {
                    Status reported = status.get();
                    exitCode.completeExceptionally(new IOException("Pod exec reported no exit status"
                        + (reported == null || reported.getMessage() == null ? "" : ": " + reported.getMessage())));
                } else {
                    exitCode.complete(code);
                }
            });
        }

        @Override
        public OutputStream stdin() {
            return stdin;
        }

        @Override
        public InputStream stdout() {
            return stdout;
        }

        @Override
        public InputStream stderr() {
            return stderr;
        }

        @Override
        public CompletableFuture<Integer> exitCode() {
            return exitCode;
        }

        @Override
        public void resize(int columns, int rows) {
            watch.resize(columns, rows);
        }

        @Override
        public void close() {
            exitCode.completeExceptionally(new IOException(CLOSED_EARLY));
            // An unread stream holds back the connection, including the server's reply to the close.
            try (stdout; stderr) {
                watch.close();
            } catch (IOException e) {
                throw new IllegalStateException("Closing a pod exec stream failed", e);
            }
        }
    }

    /** fabric8 ends a stream with an exception after a non-zero exit; here that is a plain end of stream. */
    private static final class ExecStream extends FilterInputStream {

        private final ExecWatch watch;

        ExecStream(InputStream in, ExecWatch watch) {
            super(in);
            this.watch = watch;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            try {
                return in.read(bytes, offset, length);
            } catch (IOException e) {
                if (exitedWithStatus()) {
                    return -1;
                }
                throw e;
            }
        }

        private boolean exitedWithStatus() {
            CompletableFuture<Integer> exit = watch.exitCode();
            if (!exit.isDone() || exit.isCompletedExceptionally()) {
                return false;
            }
            Integer code = exit.getNow(null);
            return code != null && code >= 0;
        }
    }
}
