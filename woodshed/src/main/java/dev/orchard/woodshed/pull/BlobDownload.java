package dev.orchard.woodshed.pull;

import dev.orchard.woodshed.upstream.UpstreamResponse;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.OptionalLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.http.HttpStatus;

/**
 * The state of one shared download, between the thread that fills the temp file and the clients that tail it.
 * All of them read through one channel, which stays valid when the file is moved or deleted and is closed by
 * the last {@link #release}. Uses a {@link ReentrantLock} so that waiting never pins a carrier thread.
 */
final class BlobDownload {

    /** PENDING until upstream has answered. REFUSED, PROXY, VERIFIED and ABORTED are final. */
    enum Phase { PENDING, REFUSED, PROXY, STREAMING, VERIFIED, ABORTED }

    record Source(String upstream, String repository) {
    }

    private final Source source;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private Phase phase = Phase.PENDING;
    /** One for the downloading thread and one for the client that started it. */
    private int references = 2;
    private FileChannel file;
    private long written;
    private OptionalLong length = OptionalLong.empty();
    private BlobService.Result.Failed refusal;
    private UpstreamResponse handover;

    BlobDownload(Source source) {
        this.source = source;
    }

    Source source() {
        return source;
    }

    void attach() {
        lock.lock();
        try {
            references++;
        } finally {
            lock.unlock();
        }
    }

    void release() {
        lock.lock();
        try {
            if (--references == 0 && file != null) {
                file.close();
            }
        } catch (IOException ignored) {
            // A read-only channel: nothing is lost.
        } finally {
            lock.unlock();
        }
    }

    void streaming(FileChannel channel, OptionalLong declared) {
        change(Phase.STREAMING, () -> {
            file = channel;
            length = declared;
        });
    }

    void progress(int bytes) {
        change(Phase.STREAMING, () -> written += bytes);
    }

    void verified() {
        change(Phase.VERIFIED, () -> {
        });
    }

    void refused(BlobService.Result.Failed failed) {
        change(Phase.REFUSED, () -> refusal = failed);
    }

    /** Not to be stored: the client that started the download takes over {@code response}. */
    void proxy(UpstreamResponse response) {
        change(Phase.PROXY, () -> handover = response);
    }

    /** Called when the downloading thread stops, so that no client is left waiting. */
    void end() {
        lock.lock();
        try {
            if (phase == Phase.PENDING) {
                refused(new BlobService.Result.Failed(HttpStatus.BAD_GATEWAY.value(), null));
            } else if (phase == Phase.STREAMING) {
                change(Phase.ABORTED, () -> {
                });
            }
        } finally {
            lock.unlock();
        }
    }

    Phase awaitStart() throws InterruptedException {
        lock.lock();
        try {
            while (phase == Phase.PENDING) {
                changed.await();
            }
            return phase;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until there is something after {@code position} that a client may have: everything once the
     * content is verified, and all but the last {@code holdBack} bytes until then.
     *
     * @return the end of what may be sent, which equals {@code position} when the blob is complete; -1 if the
     *         download failed
     */
    long awaitSendable(long position, int holdBack) throws InterruptedException {
        lock.lock();
        try {
            while (phase == Phase.STREAMING && written - holdBack <= position) {
                changed.await();
            }
            return switch (phase) {
                case STREAMING -> written - holdBack;
                case VERIFIED -> written;
                default -> -1;
            };
        } finally {
            lock.unlock();
        }
    }

    int read(ByteBuffer into, long position) throws IOException {
        return file.read(into, position);
    }

    OptionalLong length() {
        return length;
    }

    BlobService.Result.Failed refusal() {
        return refusal;
    }

    UpstreamResponse handover() {
        return handover;
    }

    private void change(Phase next, Runnable update) {
        lock.lock();
        try {
            update.run();
            phase = next;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
