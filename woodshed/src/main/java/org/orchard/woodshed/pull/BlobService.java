package org.orchard.woodshed.pull;

import org.orchard.woodshed.config.WoodshedProperties;
import org.orchard.woodshed.store.BlobStore;
import org.orchard.woodshed.store.Digest;
import org.orchard.woodshed.upstream.MinimumProgressInputStream;
import org.orchard.woodshed.upstream.UpstreamClient;
import org.orchard.woodshed.upstream.UpstreamResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import org.springframework.http.HttpStatus;

/**
 * Pull-through blobs. A miss is downloaded once, on its own thread, into a temp file that every waiting client
 * tails. The last {@code orchard.woodshed.hold-back} bytes are sent only after the content matches its digest,
 * and a stored blob is checked against its digest before anything of it is promised to a client. A response
 * that cannot be finished is cut off, and the digest then answers 500 for a while: containerd resumes a cut
 * response against the same mirror, and only an error status makes it try the real registry.
 */
@Service
public class BlobService {

    private static final Logger log = LoggerFactory.getLogger(BlobService.class);
    private static final Body EMPTY = client -> {
    };

    private final UpstreamClient upstreams;
    private final BlobStore store;
    private final ServedBytes served;
    private final WoodshedProperties properties;
    private final int holdBackBytes;
    private final int chunkBytes;
    private final Clock clock;
    private final Executor downloader;
    private final Map<Digest, BlobDownload> downloads = new ConcurrentHashMap<>();
    private final DigestWindows aborted = new DigestWindows(Integer.MAX_VALUE);
    private final StoredBlobs stored = new StoredBlobs();
    /** Digests that could not be written, which are proxied until the time given. */
    private final DigestWindows unstorable;

    @Autowired
    public BlobService(UpstreamClient upstreams, BlobStore store, ServedBytes served, WoodshedProperties properties) {
        this(upstreams, store, served, properties, Clock.systemUTC(),
                task -> Thread.ofVirtual().name("blob-download").start(task));
    }

    BlobService(UpstreamClient upstreams, BlobStore store, ServedBytes served, WoodshedProperties properties,
            Clock clock, Executor downloader) {
        this.downloader = downloader;
        this.upstreams = upstreams;
        this.store = store;
        this.served = served;
        this.properties = properties;
        this.holdBackBytes = Math.toIntExact(properties.holdBack().toBytes());
        this.chunkBytes = Math.toIntExact(properties.chunkSize().toBytes());
        this.clock = clock;
        this.unstorable = new DigestWindows(properties.writeFailureEntries());
    }

    public sealed interface Result {

        record Failed(int status, String retryAfter) implements Result {
        }

        /** {@code contentRange} is null unless the status is 206. Close it whether or not the body is written. */
        record Content(int status, OptionalLong length, String contentRange, Body body)
                implements Result, AutoCloseable {

            @Override
            public void close() throws IOException {
                body.close();
            }
        }
    }

    public interface Body extends AutoCloseable {

        /**
         * @throws IOException when the client cannot be written to
         * @throws BlobAbortedException when the rest of the blob cannot be sent; the response must be cut off
         */
        void writeTo(OutputStream client) throws IOException, InterruptedException;

        @Override
        default void close() throws IOException {
        }
    }

    /** Deliberately carries no cause: an upstream "connection reset" must not look like the client's. */
    public static final class BlobAbortedException extends RuntimeException {

        private BlobAbortedException(Digest digest) {
            super("Cutting off the response for " + digest);
        }
    }

    /**
     * The caller has validated {@code repository}; {@code upstream} is configured.
     *
     * @param head whether only the headers are wanted
     * @param range the client's Range header, or null
     */
    public Result open(String upstream, String repository, Digest digest, boolean head, String range)
            throws IOException, InterruptedException {
        if (aborted.isOpen(digest, clock.instant())) {
            return new Result.Failed(HttpStatus.INTERNAL_SERVER_ERROR.value(), null);
        }
        ByteRange wanted = head ? null : ByteRange.parse(range);
        BlobDownload.Source source = new BlobDownload.Source(upstream, repository);
        Path cached = store.find(digest).orElse(null);
        if (cached != null) {
            if (stored.intact(digest, cached)) {
                return cached(upstream, digest, cached, head, wanted);
            }
            log.warn("Stored {} does not match its digest, discarding it", digest);
            discard(digest, cached);
            // What cannot be removed cannot be replaced either.
            if (store.find(digest).isPresent()) {
                return forward(source, digest, head, wanted);
            }
        }
        if (head || wanted != null || unstorable.isOpen(digest, clock.instant())) {
            return forward(source, digest, head, wanted);
        }
        return shared(source, digest);
    }

    private Result shared(BlobDownload.Source source, Digest digest) throws IOException, InterruptedException {
        while (true) {
            BlobDownload candidate = new BlobDownload(source);
            BlobDownload download = downloads.compute(digest, (key, running) -> {
                if (running != null) {
                    running.attach();
                    return running;
                }
                // A download stores the blob before it leaves this map, so this cannot start a second one.
                return store.find(key).isPresent() ? null : candidate;
            });
            if (download == null) {
                // Stored in the meantime, so no longer a miss.
                return open(source.upstream(), source.repository(), digest, false, null);
            }
            boolean leader = download == candidate;
            if (leader) {
                start(digest, download);
            }
            switch (download.awaitStart()) {
                case REFUSED -> {
                    download.release();
                    // Another repository may well have what this one was refused.
                    if (!leader && !download.source().equals(source)) {
                        continue;
                    }
                    return download.refusal();
                }
                case PROXY -> {
                    download.release();
                    return leader ? relay(source, digest, download.handover(), false, null)
                            : forward(source, digest, false, null);
                }
                case ABORTED -> {
                    download.release();
                    return new Result.Failed(HttpStatus.BAD_GATEWAY.value(), null);
                }
                case STREAMING, VERIFIED -> {
                    return new Result.Content(HttpStatus.OK.value(), download.length(), null,
                        tail(source.upstream(), digest, download));
                }
                case PENDING -> throw new IllegalStateException("awaitStart returned while pending");
            }
        }
    }

    /** If no thread can be had, nobody is left waiting on a download that will never run. */
    private void start(Digest digest, BlobDownload download) {
        boolean running = false;
        try {
            downloader.execute(() -> run(digest, download));
            running = true;
        } finally {
            if (!running) {
                downloads.remove(digest, download);
                download.end();
                // The downloading thread's reference and the caller's.
                download.release();
                download.release();
            }
        }
    }

    private void run(Digest digest, BlobDownload download) {
        try {
            download(digest, download);
        } catch (IOException | RuntimeException e) {
            log.warn("Download of {} from {} failed: {}", digest, download.source().upstream(), e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            downloads.remove(digest, download);
            download.end();
            download.release();
        }
    }

    private void download(Digest digest, BlobDownload download) throws IOException, InterruptedException {
        UpstreamResponse response = exchange(download.source(), digest, "GET", null);
        if (response.status() != HttpStatus.OK.value()) {
            response.close();
            downloads.remove(digest, download);
            download.refused(failure(response));
            return;
        }
        Path temp = null;
        OutputStream out = null;
        boolean handedOver = false;
        boolean committed = false;
        // The response, temp file and stream are released here however this ends, unless handed over.
        try {
            OptionalLong length = contentLength(response);
            FileChannel reader = null;
            try {
                if (store.usableSpace() - properties.minFreeSpace().toBytes() >= length.orElse(0)) {
                    temp = store.newTempFile();
                    out = store.write(temp);
                    reader = FileChannel.open(temp);
                }
            } catch (IOException e) {
                log.warn("Cannot store {}, proxying it", digest, e);
            }
            if (reader == null) {
                closeAndDelete(out, temp);
                downloads.remove(digest, download);
                download.proxy(response);
                handedOver = true;
                return;
            }
            download.streaming(reader, length);
            InputStream body = timed(response, length);
            MessageDigest sha = Digest.sha256();
            byte[] buffer = new byte[chunkBytes];
            for (int read; (read = body.read(buffer)) >= 0; ) {
                try {
                    out.write(buffer, 0, read);
                } catch (IOException e) {
                    markUnstorable(digest);
                    throw e;
                }
                sha.update(buffer, 0, read);
                download.progress(read);
            }
            if (!digest.matches(sha)) {
                throw new IOException("content does not match its digest");
            }
            // Verified: whatever happens to the file now, the waiting clients can be completed.
            try {
                out.close();
                store.commit(temp, digest);
                committed = true;
            } catch (IOException e) {
                log.warn("Cannot store {}", digest, e);
                markUnstorable(digest);
            }
        } finally {
            // Before any client learns the outcome, so that a failure leaves nothing behind.
            if (!handedOver) {
                if (!committed) {
                    closeAndDelete(out, temp);
                }
                close(response.body());
            }
        }
        downloads.remove(digest, download);
        download.verified();
    }

    private Body tail(String upstream, Digest digest, BlobDownload download) {
        return new Body() {
            @Override
            public void writeTo(OutputStream client) throws IOException, InterruptedException {
                ByteBuffer buffer = ByteBuffer.allocate(chunkBytes);
                long position = 0;
                while (true) {
                    long end = download.awaitSendable(position, holdBackBytes);
                    if (end == position) {
                        return;
                    }
                    if (end < 0) {
                        throw abort(digest);
                    }
                    while (position < end) {
                        buffer.clear().limit((int) Math.min(chunkBytes, end - position));
                        int read;
                        try {
                            read = download.read(buffer, position);
                        } catch (IOException e) {
                            log.warn("Cannot read the download of {}", digest, e);
                            throw abort(digest);
                        }
                        if (read <= 0) {
                            throw abort(digest);
                        }
                        client.write(buffer.array(), 0, read);
                        served.add(false, upstream, read);
                        position += read;
                    }
                    // Nothing may be left in the buffer while this waits for upstream.
                    client.flush();
                }
            }

            @Override
            public void close() {
                download.release();
            }
        };
    }

    private void markUnstorable(Digest digest) {
        unstorable.open(digest, clock.instant().plus(properties.writeFailureWindow()));
    }

    private void discard(Digest digest, Path file) {
        stored.forget(digest);
        delete(file);
    }

    private Result cached(String upstream, Digest digest, Path file, boolean head, ByteRange range)
            throws IOException {
        long size = Files.size(file);
        if (head) {
            return new Result.Content(HttpStatus.OK.value(), OptionalLong.of(size), null, EMPTY);
        }
        long first = range == null ? 0 : range.start(size);
        long end = range == null ? size : range.end(size);
        if (range != null && first >= size) {
            return new Result.Content(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value(), OptionalLong.of(0),
                    "bytes */" + size, EMPTY);
        }
        InputStream in = Files.newInputStream(file);
        try {
            in.skipNBytes(first);
        } catch (IOException e) {
            close(in);
            throw e;
        }
        long length = end - first;
        // A response holding the whole blob is verified again: the file may have changed on disk.
        boolean whole = length == size;
        int status = range == null ? HttpStatus.OK.value() : HttpStatus.PARTIAL_CONTENT.value();
        String contentRange = range == null ? null : "bytes " + first + "-" + (end - 1) + "/" + size;
        return new Result.Content(status, OptionalLong.of(length), contentRange,
                copy(upstream, digest, in, length, true, whole, whole ? file : null));
    }

    /** Passes one client's request upstream; nothing is stored. */
    private Result forward(BlobDownload.Source source, Digest digest, boolean head, ByteRange range)
            throws InterruptedException {
        UpstreamResponse response;
        try {
            response = exchange(source, digest, head ? "HEAD" : "GET", range);
        } catch (IOException e) {
            log.warn("Upstream {} failed for {}: {}", source.upstream(), digest, e.toString());
            return new Result.Failed(HttpStatus.BAD_GATEWAY.value(), null);
        }
        return relay(source, digest, response, head, range);
    }

    private Result relay(BlobDownload.Source source, Digest digest, UpstreamResponse response, boolean head,
            ByteRange range) {
        boolean ranged = response.status() == HttpStatus.PARTIAL_CONTENT.value() && range != null;
        String contentRange = ranged ? response.headers().firstValue("Content-Range").orElse(null) : null;
        if (response.status() != HttpStatus.OK.value() && contentRange == null) {
            close(response.body());
            return failure(response);
        }
        ContentRange sent = contentRange == null ? null : ContentRange.parse(contentRange);
        // A part cannot be checked against the digest, so only what is provably a part goes unchecked.
        boolean verify = sent == null || !sent.isPart();
        // A range that is not provably the whole blob cannot be checked, so it is refused unless the client
        // asked for the whole blob anyway.
        boolean unverifiable = contentRange != null && verify && (sent == null || !sent.isWhole());
        if (unverifiable && !range.isEverything()) {
            close(response.body());
            return new Result.Failed(HttpStatus.BAD_GATEWAY.value(), null);
        }
        OptionalLong length = contentLength(response);
        Body body = copy(source.upstream(), digest, timed(response, length), Long.MAX_VALUE, false, verify, null);
        return new Result.Content(response.status(), length, contentRange, body);
    }

    /**
     * Sends {@code in} to the client. When {@code verify} is set, the content must match the digest and its end
     * is held back until it has.
     *
     * @param limit the number of bytes expected, or {@link Long#MAX_VALUE} to read to the end
     * @param discard a cached file to delete if it turns out not to match, or null
     */
    private Body copy(String upstream, Digest digest, InputStream in, long limit, boolean cached, boolean verify,
            Path discard) {
        return new Body() {
            @Override
            public void writeTo(OutputStream client) throws IOException {
                int holdBack = verify ? holdBackBytes : 0;
                MessageDigest sha = verify ? Digest.sha256() : null;
                byte[] buffer = new byte[holdBack + chunkBytes];
                int filled = 0;
                long remaining = limit;
                while (remaining > 0) {
                    int read;
                    try {
                        read = in.read(buffer, filled, (int) Math.min(chunkBytes, remaining));
                    } catch (IOException e) {
                        log.warn("Reading {} failed: {}", digest, e.toString());
                        throw abort(digest);
                    }
                    if (read < 0) {
                        break;
                    }
                    if (verify) {
                        sha.update(buffer, filled, read);
                    }
                    filled += read;
                    remaining -= read;
                    if (filled > holdBack) {
                        send(client, buffer, filled - holdBack);
                        System.arraycopy(buffer, filled - holdBack, buffer, 0, holdBack);
                        filled = holdBack;
                    }
                }
                if ((limit != Long.MAX_VALUE && remaining > 0) || (verify && !digest.matches(sha))) {
                    log.warn("Content of {} is incomplete or does not match", digest);
                    if (discard != null) {
                        discard(digest, discard);
                    }
                    throw abort(digest);
                }
                send(client, buffer, filled);
            }

            private void send(OutputStream client, byte[] buffer, int count) throws IOException {
                client.write(buffer, 0, count);
                served.add(cached, upstream, count);
            }

            @Override
            public void close() throws IOException {
                in.close();
            }
        };
    }

    private BlobAbortedException abort(Digest digest) {
        Instant now = clock.instant();
        aborted.expire(now);
        aborted.open(digest, now.plus(properties.abortWindow()));
        return new BlobAbortedException(digest);
    }

    private UpstreamResponse exchange(BlobDownload.Source source, Digest digest, String method, ByteRange range)
            throws IOException, InterruptedException {
        Map<String, String> headers = range == null ? Map.of() : Map.of("Range", range.header());
        return upstreams.exchange(source.upstream(), method, source.repository(), "blobs/" + digest, headers);
    }

    private static Result.Failed failure(UpstreamResponse response) {
        return new Result.Failed(response.failureStatus(), response.retryAfter());
    }

    private static OptionalLong contentLength(UpstreamResponse response) {
        return response.headers().firstValueAsLong("Content-Length");
    }

    private InputStream timed(UpstreamResponse response, OptionalLong length) {
        return new MinimumProgressInputStream(response.body(), clock, properties.minimumProgress().toBytes(), length);
    }

    private static void closeAndDelete(OutputStream out, Path temp) {
        if (out != null) {
            close(out);
        }
        if (temp != null) {
            delete(temp);
        }
    }

    /** Never throws: the caller has a failure of its own to report. */
    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Cannot delete {}", file, e);
        }
    }

    private static void close(AutoCloseable resource) {
        try {
            resource.close();
        } catch (Exception e) {
            log.debug("Close failed", e);
        }
    }

}
