package org.orchard.woodshed.pull;

import org.orchard.woodshed.FakeRegistry;
import org.orchard.woodshed.FakeRegistry.Reply;
import org.orchard.woodshed.SteppingTime;
import org.orchard.woodshed.config.WoodshedProperties;
import org.orchard.woodshed.pull.BlobService.BlobAbortedException;
import org.orchard.woodshed.pull.BlobService.Result;
import org.orchard.woodshed.store.BlobStore;
import org.orchard.woodshed.store.Digest;
import org.orchard.woodshed.store.FileBlobStore;
import org.orchard.woodshed.upstream.UpstreamClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BlobServiceTest {

    private static final int SIZE = 300 * 1024;
    private static final long GIB = 1L << 30;
    private static final String REPOSITORY = "library/a";

    @Test
    @Timeout(20)
    void downloadThreadThatCannotStart_doesNotStrandLaterRequests(@TempDir Path storage) throws Exception {
        byte[] bytes = "a blob".getBytes(StandardCharsets.UTF_8);
        Digest digest = Digest.of(bytes);
        try (FakeRegistry registry = FakeRegistry.start()) {
            registry.stub("/v2/library/a/blobs/" + digest, Reply.ok(bytes));
            var properties = properties(registry);
            AtomicBoolean failing = new AtomicBoolean(true);
            try (UpstreamClient client = new UpstreamClient(properties)) {
                BlobService blobs = new BlobService(client, new FileBlobStore(storage),
                        new ServedBytes(new SimpleMeterRegistry()), properties, task -> {
                            if (failing.get()) {
                                throw new OutOfMemoryError("unable to create native thread");
                            }
                            Thread.ofVirtual().start(task);
                        });
                assertThatThrownBy(() -> blobs.open("docker.io", "library/a", digest, false, null))
                        .isInstanceOf(OutOfMemoryError.class);

                failing.set(false);
                try (var content = (Result.Content) blobs.open("docker.io", "library/a", digest, false, null)) {
                    ByteArrayOutputStream received = new ByteArrayOutputStream();
                    content.body().writeTo(received);
                    assertThat(received.toByteArray()).isEqualTo(bytes);
                }
            }
        }
    }

    /** A corrupted download is cut off, and the digest is refused for the abort window before upstream is asked again. */
    @Test
    @Timeout(60)
    void abortedBlob_isRefusedForTheAbortWindow_thenFetchedAgain(@TempDir Path storage) throws Exception {
        byte[] bytes = bytes(SIZE, 1);
        Digest digest = Digest.of(bytes);
        try (Fixture f = new Fixture(storage, Duration.ofSeconds(3), Duration.ofHours(1))) {
            f.registry.stub(f.path(digest), Reply.ok(bytes).corrupted(), Reply.ok(bytes));

            assertThatThrownBy(() -> drain(f.open(digest, false, null))).isInstanceOf(BlobAbortedException.class);

            assertRefused(f.open(digest, false, null));
            assertRefused(f.open(digest, true, null));
            assertRefused(f.open(digest, false, "bytes=10-"));
            assertThat(f.registry.requests(f.path(digest))).hasSize(1);

            Thread.sleep(3_100);
            assertThat(bodyOf(f.open(digest, false, null))).isEqualTo(bytes);
            assertThat(f.registry.requests(f.path(digest))).hasSize(2);
        }
    }

    /** A blob that cannot be written is cut off, proxied without storing for the write-failure window, then stored again. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(60)
    void writeFailsMidDownload_aborts_thenProxiesWithoutStoring(boolean knownLength, @TempDir Path storage)
            throws Exception {
        byte[] bytes = bytes(SIZE, 2);
        Digest digest = Digest.of(bytes);
        try (Fixture f = new Fixture(storage, Duration.ofSeconds(2), Duration.ofSeconds(8))) {
            Reply reply = Reply.ok(bytes);
            f.registry.stub(f.path(digest), knownLength ? reply : reply.withoutContentLength());
            f.store.failWritesAfter = SIZE / 2;

            assertThatThrownBy(() -> drain(f.open(digest, false, null))).isInstanceOf(BlobAbortedException.class);
            assertThat(f.store.find(digest)).isEmpty();
            assertRefused(f.open(digest, false, null));

            f.store.failWritesAfter = Integer.MAX_VALUE;
            Thread.sleep(2_100);
            assertThat(bodyOf(f.open(digest, false, null))).isEqualTo(bytes);
            assertThat(f.store.find(digest)).isEmpty();
            assertThat(f.registry.requests(f.path(digest))).hasSize(2);

            Thread.sleep(6_100);
            assertThat(bodyOf(f.open(digest, false, null))).isEqualTo(bytes);
            assertThat(f.store.find(digest)).isPresent();
        }
    }

    /** A blob that cannot be committed is still served verified, and proxied for the write-failure window before storing again. */
    @Test
    @Timeout(60)
    void commitFails_clientStillGetsTheVerifiedBlob_thenProxiesForTheWindow(@TempDir Path storage) throws Exception {
        byte[] bytes = bytes(SIZE, 3);
        Digest digest = Digest.of(bytes);
        try (Fixture f = new Fixture(storage, Duration.ofSeconds(60), Duration.ofSeconds(3))) {
            f.registry.stub(f.path(digest), Reply.ok(bytes));
            f.store.failCommit = true;

            assertThat(bodyOf(f.open(digest, false, null))).isEqualTo(bytes);
            assertThat(f.store.find(digest)).isEmpty();

            f.store.failCommit = false;
            assertThat(bodyOf(f.open(digest, false, null))).isEqualTo(bytes);
            assertThat(f.store.find(digest)).isEmpty();

            Thread.sleep(3_100);
            assertThat(bodyOf(f.open(digest, false, null))).isEqualTo(bytes);
            assertThat(f.store.find(digest)).isPresent();
        }
    }

    /** A download that trickles past the rate limit fails, and the digest is then refused for a minute. */
    @ParameterizedTest
    @ValueSource(strings = {"store", "proxy", "range"})
    @Timeout(60)
    void trickledBlob_failsLikeAnyOtherUpstreamFailure(String path, @TempDir Path storage) throws Exception {
        byte[] bytes = bytes(100, 4);
        Digest digest = Digest.of(bytes);
        Executor slow = task -> Thread.ofVirtual().start(() -> {
            try (var time = SteppingTime.step(Duration.ofSeconds(31))) {
                task.run();
            }
        });
        try (Fixture f = new Fixture(storage, Duration.ofSeconds(60), Duration.ofHours(1), slow)) {
            Reply reply = path.equals("range")
                    ? Reply.status(206).withBody(bytes).withHeader("Content-Range", "bytes 10-109/1000")
                    : Reply.ok(bytes);
            f.registry.stub(f.path(digest), reply.trickled(Duration.ofMillis(20)));
            f.store.usableSpace = path.equals("proxy") ? 0 : 100 * GIB;
            String range = path.equals("range") ? "bytes=10-" : null;

            // Every reading of the time is 31 s later than the last: each gap is allowed, the rate is not.
            try (var time = SteppingTime.step(Duration.ofSeconds(31))) {
                assertThatThrownBy(() -> drain(f.open(digest, false, range)))
                        .isInstanceOf(BlobAbortedException.class);
            }

            assertRefused(f.open(digest, false, null));
            assertThat(f.store.find(digest)).isEmpty();
        }
    }

    private static void assertRefused(Result result) {
        assertThat(result).isInstanceOfSatisfying(Result.Failed.class,
                failed -> assertThat(failed.status()).isEqualTo(500));
    }

    private static void drain(Result result) throws Exception {
        if (result instanceof Result.Content content) {
            try (content) {
                content.body().writeTo(OutputStream.nullOutputStream());
            }
        }
    }

    private static byte[] bodyOf(Result result) throws Exception {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        try (var content = (Result.Content) result) {
            content.body().writeTo(received);
        }
        return received.toByteArray();
    }

    private static byte[] bytes(int size, long seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static WoodshedProperties properties(FakeRegistry registry) {
        return properties(registry, Duration.ofSeconds(60), Duration.ofHours(1));
    }

    private static WoodshedProperties properties(FakeRegistry registry, Duration abortWindow,
            Duration writeFailureWindow) {
        return new WoodshedProperties(null,
                Map.of("docker.io", new WoodshedProperties.Upstream(registry.url())),
                Duration.ofSeconds(5), Duration.ofSeconds(5), 256,
                Duration.ofSeconds(60), Duration.ofHours(24), DataSize.ofMegabytes(1),
                DataSize.ofGigabytes(1), abortWindow, 1024, writeFailureWindow, DataSize.ofKilobytes(64), DataSize.ofKilobytes(64), DataSize.ofKilobytes(64));
    }

    /** A blob service over a fake registry, with short windows where a test waits them out and a store the test can break. */
    private static final class Fixture implements AutoCloseable {

        final FakeRegistry registry;
        final ControllableStore store;
        final UpstreamClient upstreams;
        final BlobService blobs;

        Fixture(Path storage) throws IOException {
            this(storage, Duration.ofSeconds(60), Duration.ofHours(1));
        }

        Fixture(Path storage, Duration abortWindow, Duration writeFailureWindow) throws IOException {
            this(storage, abortWindow, writeFailureWindow,
                    task -> Thread.ofVirtual().name("blob-download").start(task));
        }

        Fixture(Path storage, Duration abortWindow, Duration writeFailureWindow, Executor threads)
                throws IOException {
            registry = FakeRegistry.start();
            upstreams = new UpstreamClient(properties(registry));
            store = new ControllableStore(new FileBlobStore(storage));
            blobs = new BlobService(upstreams, store, new ServedBytes(new SimpleMeterRegistry()),
                    properties(registry, abortWindow, writeFailureWindow), threads);
        }

        String path(Digest digest) {
            return "/v2/" + REPOSITORY + "/blobs/" + digest;
        }

        Result open(Digest digest, boolean head, String range) throws Exception {
            return blobs.open("docker.io", REPOSITORY, digest, head, range);
        }

        @Override
        public void close() throws Exception {
            upstreams.close();
            registry.close();
        }
    }

    /** Fails on demand, as a full disk or a failed commit would. */
    static final class ControllableStore implements BlobStore {

        private final BlobStore delegate;
        volatile long usableSpace = 100 * GIB;
        volatile int failWritesAfter = Integer.MAX_VALUE;
        volatile boolean failCommit;

        ControllableStore(BlobStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public Optional<Path> find(Digest d) {
            return delegate.find(d);
        }

        @Override
        public Path newTempFile() throws IOException {
            return delegate.newTempFile();
        }

        @Override
        public OutputStream write(Path temp) throws IOException {
            int limit = failWritesAfter;
            return new FilterOutputStream(delegate.write(temp)) {
                private long written;

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (written + length > limit) {
                        throw new IOException("scripted full disk");
                    }
                    out.write(bytes, offset, length);
                    written += length;
                }
            };
        }

        @Override
        public void commit(Path temp, Digest d) throws IOException {
            if (failCommit) {
                throw new IOException("scripted commit failure");
            }
            delegate.commit(temp, d);
        }

        @Override
        public long usableSpace() {
            return usableSpace;
        }
    }
}
