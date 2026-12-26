package dev.orchard.woodshed.pull;

import dev.orchard.woodshed.store.BlobStore;
import dev.orchard.woodshed.store.Digest;
import dev.orchard.woodshed.upstream.MinimumProgressInputStream;
import dev.orchard.woodshed.upstream.UpstreamClient;
import dev.orchard.woodshed.upstream.UpstreamResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pull-through blobs. A miss is downloaded once, on its own thread, into a temp file that every waiting client
 * tails; the last {@value #HOLD_BACK} bytes are sent only after the content matches its digest. A stored blob
 * is checked against its digest before anything of it is promised to a client. When a response
 * cannot be finished it is cut off, and the digest then answers 500 for a while: containerd resumes a cut
 * response against the same mirror, and only an error status makes it try the real registry.
 */
@Service
public class BlobService {

    private static final int HOLD_BACK = 64 * 1024;
    private static final int CHUNK = 64 * 1024;
    private static final long FREE_SPACE_TO_KEEP = 1L << 30;
    private static final Duration ABORT_WINDOW = Duration.ofSeconds(60);
    private static final int MAX_WRITE_FAILURES = 1024;
    private static final Duration WRITE_FAILURE_WINDOW = Duration.ofHours(1);
    private static final int BAD_GATEWAY = 502;
    private static final int TOO_MANY_REQUESTS = 429;
    private static final int UNAVAILABLE = 503;
    /** One range only: several would be answered as multipart, and anything else is not worth forwarding. */
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d{0,18})-(\\d{0,18})");
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d{1,18})-(\\d{1,18})/(\\d{1,18}|\\*)");
    /** What a download must receive in each {@link MinimumProgressInputStream#WINDOW}. */
    private static final int MINIMUM_PROGRESS = 64 * 1024;
    private static final Logger log = LoggerFactory.getLogger(BlobService.class);

    private final UpstreamClient upstreams;
    private final BlobStore store;
    private final ServedBytes served;
    private final Clock clock;
    private final Executor downloader;
    private final Map<Digest, BlobDownload> downloads = new ConcurrentHashMap<>();
    private final Map<Digest, Instant> abortedUntil = new ConcurrentHashMap<>();
    /** Stored files found to match their digest, as they were then. */
    private final Map<Digest, Stamp> verified = new ConcurrentHashMap<>();
    /** Digests that could not be written, which are proxied until the time given. */
    private final Map<Digest, Instant> unstorableUntil = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Digest, Instant> eldest) {
                    return size() > MAX_WRITE_FAILURES;
                }
            });

    @Autowired
    public BlobService(UpstreamClient upstreams, BlobStore store, ServedBytes served, ObjectProvider<Clock> clock) {
        this(upstreams, store, served, clock.getIfAvailable(Clock::systemUTC),
                task -> Thread.ofVirtual().name("blob-download").start(task));
    }

    BlobService(UpstreamClient upstreams, BlobStore store, ServedBytes served, Clock clock, Executor downloader) {
        this.downloader = downloader;
        this.upstreams = upstreams;
        this.store = store;
        this.served = served;
        this.clock = clock;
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
        Instant until = abortedUntil.get(digest);
        if (until != null && clock.instant().isBefore(until)) {
            return new Result.Failed(500, null);
        }
        ByteRange wanted = head ? null : ByteRange.parse(range);
        BlobDownload.Source source = new BlobDownload.Source(upstream, repository);
        Path cached = store.find(digest).orElse(null);
        if (cached != null) {
            if (intact(digest, cached)) {
                return cached(upstream, digest, cached, head, wanted);
            }
            log.warn("Stored {} does not match its digest, discarding it", digest);
            discard(digest, cached);
            // What cannot be removed cannot be replaced either.
            if (store.find(digest).isPresent()) {
                return forward(source, digest, head, wanted);
            }
        }
        if (head || wanted != null || unstorable(digest)) {
            return forward(source, digest, head, wanted);
        }
        return shared(source, digest);
    }

    private Result shared(BlobDownload.Source source, Digest digest) throws IOException, InterruptedException {
        while (true) {
            BlobDownload[] started = new BlobDownload[1];
            BlobDownload download = downloads.compute(digest, (key, running) -> {
                if (running != null) {
                    running.attach();
                    return running;
                }
                // A download stores the blob before it leaves this map, so this cannot start a second one.
                if (store.find(key).isPresent()) {
                    return null;
                }
                started[0] = new BlobDownload(source);
                return started[0];
            });
            if (download == null) {
                // Stored in the meantime, so no longer a miss.
                return open(source.upstream(), source.repository(), digest, false, null);
            }
            boolean leader = started[0] != null;
            if (leader) {
                start(digest, download);
            }
            BlobDownload.Phase phase = download.awaitStart();
            if (phase == BlobDownload.Phase.REFUSED) {
                download.release();
                // Another repository may well have what this one was refused.
                if (!leader && !download.source().equals(source)) {
                    continue;
                }
                return download.refusal();
            }
            if (phase == BlobDownload.Phase.PROXY) {
                download.release();
                return leader ? relay(source, digest, download.handover(), false, null)
                        : forward(source, digest, false, null);
            }
            return new Result.Content(200, download.length(), null, tail(source.upstream(), digest, download));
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
        if (response.status() != 200) {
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
                if (store.usableSpace() - FREE_SPACE_TO_KEEP >= length.orElse(0)) {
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
            MessageDigest sha = sha256();
            byte[] buffer = new byte[CHUNK];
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
            if (!matches(sha, digest)) {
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
                ByteBuffer buffer = ByteBuffer.allocate(CHUNK);
                long position = 0;
                while (true) {
                    long end = download.awaitSendable(position, HOLD_BACK);
                    if (end == position) {
                        return;
                    }
                    if (end < 0) {
                        throw abort(digest);
                    }
                    while (position < end) {
                        buffer.clear().limit((int) Math.min(CHUNK, end - position));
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

    private boolean unstorable(Digest digest) {
        Instant until = unstorableUntil.get(digest);
        if (until == null || clock.instant().isBefore(until)) {
            return until != null;
        }
        unstorableUntil.remove(digest, until);
        return false;
    }

    private void markUnstorable(Digest digest) {
        unstorableUntil.put(digest, clock.instant().plus(WRITE_FAILURE_WINDOW));
    }

    /**
     * Whether the stored file may be served. It is hashed once, and again only when its size or modification
     * time has changed; a response holding the whole blob is also verified as it is sent.
     */
    private boolean intact(Digest digest, Path file) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            Stamp stamp = new Stamp(attributes.size(), attributes.lastModifiedTime());
            if (stamp.equals(verified.get(digest))) {
                return true;
            }
            MessageDigest sha = sha256();
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), sha)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            if (!matches(sha, digest)) {
                return false;
            }
            verified.put(digest, stamp);
            return true;
        } catch (IOException e) {
            log.warn("Cannot read stored {}: {}", digest, e.toString());
            return false;
        }
    }

    private void discard(Digest digest, Path file) {
        verified.remove(digest);
        delete(file);
    }

    private Result cached(String upstream, Digest digest, Path file, boolean head, ByteRange range)
            throws IOException {
        long size = Files.size(file);
        if (head) {
            return new Result.Content(200, OptionalLong.of(size), null, client -> {
            });
        }
        long first = 0;
        long end = size;
        if (range != null) {
            first = range.first() != null ? range.first() : Math.max(0, size - range.last());
            end = range.first() != null && range.last() != null ? Math.min(size, range.last() + 1) : size;
            if (first >= size) {
                return new Result.Content(416, OptionalLong.of(0), "bytes */" + size, client -> {
                });
            }
        }
        InputStream in = Files.newInputStream(file);
        try {
            in.skipNBytes(first);
        } catch (IOException e) {
            in.close();
            throw e;
        }
        long length = end - first;
        // A response holding the whole blob is verified again: the file may have changed on disk.
        Path verify = length == size ? file : null;
        return new Result.Content(range == null ? 200 : 206, OptionalLong.of(length),
                range == null ? null : "bytes " + first + "-" + (end - 1) + "/" + size,
                copy(upstream, digest, in, length, true, verify != null, verify));
    }

    /** Passes one client's request upstream; nothing is stored. */
    private Result forward(BlobDownload.Source source, Digest digest, boolean head, ByteRange range)
            throws InterruptedException {
        UpstreamResponse response;
        try {
            response = exchange(source, digest, head ? "HEAD" : "GET", range);
        } catch (IOException e) {
            log.warn("Upstream {} failed for {}: {}", source.upstream(), digest, e.toString());
            return new Result.Failed(BAD_GATEWAY, null);
        }
        return relay(source, digest, response, head, range);
    }

    private Result relay(BlobDownload.Source source, Digest digest, UpstreamResponse response, boolean head,
            ByteRange range) {
        String contentRange = response.status() == 206 && range != null
                ? response.headers().firstValue("Content-Range").orElse(null) : null;
        if (response.status() != 200 && contentRange == null) {
            close(response.body());
            return failure(response);
        }
        // A part cannot be checked against the digest, so only what is provably a part goes unchecked.
        boolean verify = contentRange == null || !isPart(contentRange);
        // What may or may not be the whole blob is only of use to a client that asked for the whole.
        if (contentRange != null && verify && !covers(contentRange) && !range.isEverything()) {
            close(response.body());
            return new Result.Failed(BAD_GATEWAY, null);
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
                int holdBack = verify ? HOLD_BACK : 0;
                MessageDigest sha = verify ? sha256() : null;
                byte[] buffer = new byte[holdBack + CHUNK];
                int filled = 0;
                long remaining = limit;
                while (remaining > 0) {
                    int read;
                    try {
                        read = in.read(buffer, filled, (int) Math.min(CHUNK, remaining));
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
                if ((limit != Long.MAX_VALUE && remaining > 0) || (verify && !matches(sha, digest))) {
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
        abortedUntil.values().removeIf(until -> !now.isBefore(until));
        abortedUntil.put(digest, now.plus(ABORT_WINDOW));
        return new BlobAbortedException(digest);
    }

    private UpstreamResponse exchange(BlobDownload.Source source, Digest digest, String method, ByteRange range)
            throws IOException, InterruptedException {
        Map<String, String> headers = range == null ? Map.of() : Map.of("Range", range.header());
        return upstreams.exchange(source.upstream(), method, source.repository(), "blobs/" + digest, headers);
    }

    private static Result.Failed failure(UpstreamResponse response) {
        int status = response.status() >= 400 ? response.status() : BAD_GATEWAY;
        // containerd retries a 429 on the same host at once, several times over.
        if (status == TOO_MANY_REQUESTS) {
            status = UNAVAILABLE;
        }
        return new Result.Failed(status, response.headers().firstValue("Retry-After").orElse(null));
    }

    private static OptionalLong contentLength(UpstreamResponse response) {
        return response.headers().firstValueAsLong("Content-Length");
    }

    /** Whether the header shows that bytes of the blob are missing from the response. */
    private static boolean isPart(String contentRange) {
        Matcher matcher = parse(contentRange);
        return matcher != null && !covers(contentRange)
                && (Long.parseLong(matcher.group(1)) > 0 || !matcher.group(3).equals("*"));
    }

    /** Whether the header shows that the response is the whole blob. */
    private static boolean covers(String contentRange) {
        Matcher matcher = parse(contentRange);
        return matcher != null && !matcher.group(3).equals("*") && Long.parseLong(matcher.group(1)) == 0
                && Long.parseLong(matcher.group(2)) + 1 == Long.parseLong(matcher.group(3));
    }

    /** Null unless the header is a well-formed, self-consistent Content-Range. */
    private static Matcher parse(String contentRange) {
        Matcher matcher = CONTENT_RANGE.matcher(contentRange);
        if (!matcher.matches()) {
            return null;
        }
        long first = Long.parseLong(matcher.group(1));
        long last = Long.parseLong(matcher.group(2));
        boolean inside = matcher.group(3).equals("*") || last < Long.parseLong(matcher.group(3));
        return first <= last && inside ? matcher : null;
    }

    private InputStream timed(UpstreamResponse response, OptionalLong length) {
        return new MinimumProgressInputStream(response.body(), clock, MINIMUM_PROGRESS, length);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean matches(MessageDigest sha, Digest digest) {
        return HexFormat.of().formatHex(sha.digest()).equals(digest.hex());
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

    private record Stamp(long size, FileTime modified) {
    }

    /** A single byte range; either end may be null, but not both. */
    private record ByteRange(Long first, Long last) {

        /** Null if the header is absent or is not one well-formed range, in which case it is ignored. */
        static ByteRange parse(String header) {
            Matcher matcher = header == null ? null : RANGE.matcher(header);
            if (matcher == null || !matcher.matches()) {
                return null;
            }
            Long first = matcher.group(1).isEmpty() ? null : Long.valueOf(matcher.group(1));
            Long last = matcher.group(2).isEmpty() ? null : Long.valueOf(matcher.group(2));
            boolean empty = first == null && last == null;
            boolean reversed = first != null && last != null && first > last;
            return empty || reversed ? null : new ByteRange(first, last);
        }

        /** Whether this asks for the whole blob, however long it is. */
        boolean isEverything() {
            return first != null && first == 0 && last == null;
        }

        String header() {
            return "bytes=" + (first == null ? "" : first) + "-" + (last == null ? "" : last);
        }
    }
}
