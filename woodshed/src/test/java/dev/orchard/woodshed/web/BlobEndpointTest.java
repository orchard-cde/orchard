package dev.orchard.woodshed.web;

import dev.orchard.woodshed.FakeRegistry;
import dev.orchard.woodshed.FakeRegistry.Reply;
import dev.orchard.woodshed.pull.BlobService;
import dev.orchard.woodshed.store.BlobStore;
import dev.orchard.woodshed.store.Digest;
import dev.orchard.woodshed.store.FileBlobStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "orchard.woodshed.idle-read-timeout=5s")
class BlobEndpointTest {

    private static final long GIB = 1L << 30;
    private static final int SIZE = 300 * 1024;
    private static final int HOLD_BACK = 64 * 1024;
    /** Large enough that a server writing to a departed client is bound to notice. */
    private static final int LARGE = 8 * 1024 * 1024;
    private static final FakeRegistry REGISTRY = startRegistry();

    @TempDir
    static Path storage;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("orchard.woodshed.storage.file.base-path", storage::toString);
        registry.add("orchard.woodshed.upstreams.[docker.io].url", () -> REGISTRY.url().toString());
        registry.add("orchard.woodshed.upstreams.[ghcr.io].url", () -> REGISTRY.url() + "/ghcr");
    }

    @TestConfiguration
    static class Doubles {

        @Bean
        MutableClock clock() {
            return new MutableClock();
        }

        @Bean
        @Primary
        ControllableStore controllableStore(FileBlobStore files) {
            return new ControllableStore(files);
        }

        /** Signals when the server has finished with a request that carries {@code X-Done}. */
        @Bean
        Filter completionFilter() {
            return (request, response, chain) -> {
                String id = ((HttpServletRequest) request).getHeader("X-Done");
                try {
                    chain.doFilter(request, response);
                } finally {
                    if (id != null) {
                        done(id).countDown();
                    }
                }
            };
        }
    }

    private static final Map<String, CountDownLatch> DONE = new ConcurrentHashMap<>();

    private static CountDownLatch done(String id) {
        return DONE.computeIfAbsent(id, key -> new CountDownLatch(1));
    }

    static final class MutableClock extends Clock {

        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        /** Added on every reading, so that whatever is timed appears to take this long. */
        volatile Duration step = Duration.ZERO;

        synchronized void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public synchronized Instant instant() {
            now = now.plus(step);
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    static final class ControllableStore implements BlobStore {

        private final BlobStore delegate;
        volatile long usableSpace;
        volatile int failWritesAfter;
        volatile boolean failCommit;
        volatile boolean breakOpen;

        ControllableStore(BlobStore delegate) {
            this.delegate = delegate;
            reset();
        }

        void reset() {
            usableSpace = 100 * GIB;
            failWritesAfter = Integer.MAX_VALUE;
            failCommit = false;
            breakOpen = false;
        }

        @Override
        public java.util.Optional<Path> find(Digest d) {
            return delegate.find(d);
        }

        @Override
        public Path newTempFile() throws IOException {
            return delegate.newTempFile();
        }

        @Override
        public OutputStream write(Path temp) throws IOException {
            if (breakOpen) {
                throw new IllegalStateException("scripted bug in the store");
            }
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

    @AfterAll
    static void stopRegistry() {
        REGISTRY.close();
    }

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @LocalServerPort
    private int port;

    @Autowired
    private ControllableStore store;

    @Autowired
    private MutableClock clock;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private BlobService blobs;

    @BeforeEach
    void resetStore() {
        store.reset();
        clock.step = Duration.ZERO;
    }

    @Test
    void miss_thenHit_oneUpstreamGet_identicalBytes() throws Exception {
        Blob blob = blob("miss", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));

        var miss = get(blob.url("library/a"));
        var hit = get(blob.url("library/a"));

        for (var response : List.of(miss, hit)) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(blob.bytes);
            assertThat(response.headers().firstValue("Content-Length")).contains(Integer.toString(SIZE));
            assertThat(response.headers().firstValue("Docker-Content-Digest")).contains(blob.digest.toString());
            assertThat(response.headers().firstValue("Content-Type")).contains("application/octet-stream");
        }
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(1);
        assertStored(blob);
    }

    @Test
    void sameDigestOtherRepositoryAndUpstream_noSecondDownload() throws Exception {
        Blob blob = blob("dedup", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        get(blob.url("library/a"));
        int before = REGISTRY.requests().size();

        var response = get(blob.url("owner/b") + "?ns=ghcr.io");

        assertThat(response.body()).isEqualTo(blob.bytes);
        assertThat(REGISTRY.requests()).hasSize(before);
    }

    @Test
    void concurrentMisses_oneUpstreamGet_allReceiveFullBytes() throws Exception {
        Blob blob = blob("concurrent", SIZE);
        CountDownLatch release = new CountDownLatch(1);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes).stallAfter(SIZE / 2, release));

        // Response headers arrive only once a client has joined the download.
        List<InputStream> clients = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            clients.add(open(blob.url("library/a")).body());
        }
        release.countDown();

        for (InputStream client : clients) {
            assertThat(client.readAllBytes()).isEqualTo(blob.bytes);
        }
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(1);
    }

    @Test
    void joinerFromAnotherRepository_isNotGivenTheFirstOnesRefusal() throws Exception {
        Blob blob = blob("other-repository", SIZE);
        CountDownLatch release = new CountDownLatch(1);
        replyWhenReleased(blob.path("library/a"), release, Reply.status(404));
        REGISTRY.stub(blob.path("library/b"), Reply.ok(blob.bytes));

        var first = inFlight("library/a", blob);
        var same = joining("library/a", blob);
        var other = joining("library/b", blob);
        release.countDown();

        assertThat(first.get()).isEqualTo(new BlobService.Result.Failed(404, null));
        assertThat(same.get()).isEqualTo(new BlobService.Result.Failed(404, null));
        try (var content = (BlobService.Result.Content) other.get()) {
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            content.body().writeTo(received);
            assertThat(received.toByteArray()).isEqualTo(blob.bytes);
        }
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(1);
        assertThat(REGISTRY.requests(blob.path("library/b"))).hasSize(1);
    }

    @Test
    void joinerOfADownloadThatCannotBeStored_getsItsOwnProxiedCopy() throws Exception {
        Blob blob = blob("joined-proxy", SIZE);
        CountDownLatch release = new CountDownLatch(1);
        replyWhenReleased(blob.path("library/a"), release, Reply.ok(blob.bytes));
        store.usableSpace = 0;

        var first = inFlight("library/a", blob);
        var second = joining("library/a", blob);
        release.countDown();

        for (var client : List.of(first, second)) {
            try (var content = (BlobService.Result.Content) client.get()) {
                ByteArrayOutputStream received = new ByteArrayOutputStream();
                content.body().writeTo(received);
                assertThat(received.toByteArray()).isEqualTo(blob.bytes);
            }
        }
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(2);
        assertNothingStored(blob);
    }

    /** Holds every answer on {@code path} until {@code release}. */
    private static void replyWhenReleased(String path, CountDownLatch release, Reply reply) {
        REGISTRY.handle(path, request -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return reply;
        });
    }

    /** Starts a download and returns once upstream has been asked. */
    private FutureTask<BlobService.Result> inFlight(String repository, Blob blob) throws InterruptedException {
        var task = start(repository, blob).task();
        while (REGISTRY.requests(blob.path("library/a")).isEmpty()) {
            Thread.sleep(5);
        }
        return task;
    }

    /** Returns once the caller is waiting on the download already in flight. */
    private FutureTask<BlobService.Result> joining(String repository, Blob blob) throws InterruptedException {
        var caller = start(repository, blob);
        while (caller.thread().getState() != Thread.State.WAITING) {
            Thread.sleep(5);
        }
        return caller.task();
    }

    private Caller start(String repository, Blob blob) {
        var task = new FutureTask<>(() -> blobs.open("docker.io", repository, blob.digest, false, null));
        return new Caller(task, Thread.ofPlatform().daemon().start(task));
    }

    private record Caller(FutureTask<BlobService.Result> task, Thread thread) {
    }

    @Test
    void oneClientDisconnects_othersStillComplete() throws Exception {
        Blob blob = blob("disconnect-others", LARGE);
        CountDownLatch release = new CountDownLatch(1);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes).stallAfter(LARGE / 4, release));

        Socket leaving = rawGet(blob.url("library/a"), "leaver-" + blob.digest.hex());
        InputStream staying = open(blob.url("library/a")).body();
        abandon(leaving);
        release.countDown();

        assertThat(staying.readAllBytes()).isEqualTo(blob.bytes);
        assertThat(done("leaver-" + blob.digest.hex()).await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(1);
        assertStored(blob);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void clientDisconnect_doesNotTriggerThe500Window(boolean storing) throws Exception {
        Blob blob = blob("disconnect-window-" + storing, LARGE);
        CountDownLatch release = new CountDownLatch(1);
        REGISTRY.stub(blob.path("library/a"),
                Reply.ok(blob.bytes).stallAfter(LARGE / 4, release), Reply.ok(blob.bytes));
        store.usableSpace = storing ? 100 * GIB : 0;

        abandon(rawGet(blob.url("library/a"), "gone-" + blob.digest.hex()));
        release.countDown();
        assertThat(done("gone-" + blob.digest.hex()).await(30, TimeUnit.SECONDS)).isTrue();

        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);
    }

    @ParameterizedTest
    @ValueSource(ints = {100, SIZE})
    void wrongBytes_clientSeesTruncation_nothingStored(int size) throws Exception {
        Blob blob = blob("wrong-" + size, size);
        assertWrongBytesAreCut(blob, Reply.ok(blob.bytes).corrupted(), size - 1);
    }

    @ParameterizedTest
    @ValueSource(ints = {100, SIZE})
    void wrongBytes_noUpstreamContentLength_stillNotCompleted(int size) throws Exception {
        Blob blob = blob("wrong-chunked-" + size, size);
        // Upstream sends every byte and only later ends the body.
        assertWrongBytesAreCut(blob, Reply.ok(blob.bytes).corrupted().withoutContentLength(), size);
    }

    /**
     * Upstream pauses after {@code sentBeforePause} bytes until the client has everything it may have without
     * the content being verified, which is all but the last {@value #HOLD_BACK} bytes of what has arrived.
     */
    private void assertWrongBytesAreCut(Blob blob, Reply reply, int sentBeforePause) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        REGISTRY.stub(blob.path("library/a"), reply.stallAfter(sentBeforePause, release));
        int unverified = Math.max(0, sentBeforePause - HOLD_BACK);

        var response = open(blob.url("library/a"));
        assertThat(response.statusCode()).isEqualTo(200);
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        try (InputStream body = response.body()) {
            received.write(body.readNBytes(unverified));
            release.countDown();
            assertThatThrownBy(() -> body.transferTo(received)).isInstanceOf(IOException.class);
        }

        // Upstream's last byte may arrive, and release one more, before the end of its body does.
        assertThat(received.size()).isLessThanOrEqualTo(Math.max(0, blob.bytes.length - HOLD_BACK));
        assertNothingStored(blob);
    }

    @Test
    void noUpstreamContentLength_goodBytes_completedAndStored() throws Exception {
        Blob blob = blob("chunked", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes).withoutContentLength());

        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);

        assertStored(blob);
    }

    @Test
    void http10Client_unknownLength_refused_soACutCannotPassForTheEnd() throws Exception {
        Blob blob = blob("http10", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes).corrupted().withoutContentLength());

        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.getOutputStream().write(("GET " + blob.url("library/a") + " HTTP/1.0\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertThat(answer).startsWith("HTTP/1.1 502");
        }
    }

    @Test
    void afterAbort_sameDigest_500_includingRange_for60s_thenRetriesUpstream() throws Exception {
        Blob blob = blob("window", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes).corrupted(), Reply.ok(blob.bytes));
        assertTruncated(blob.url("library/a"), SIZE);

        assertThat(get(blob.url("library/a")).statusCode()).isEqualTo(500);
        assertThat(head(blob.url("library/a")).statusCode()).isEqualTo(500);
        assertThat(get(blob.url("library/a"), "bytes=10-").statusCode()).isEqualTo(500);
        assertThat(get(blob.url("owner/b") + "?ns=ghcr.io").statusCode()).isEqualTo(500);
        clock.advance(Duration.ofSeconds(59));
        assertThat(get(blob.url("library/a")).statusCode()).isEqualTo(500);
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(1);

        clock.advance(Duration.ofSeconds(1));
        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(2);
    }

    @Test
    void upstreamStallsMidBody_clientSeesTruncation() throws Exception {
        Blob blob = blob("stall", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes).stallAfter(SIZE / 2));

        assertTruncated(blob.url("library/a"), SIZE);

        assertNothingStored(blob);
        assertThat(get(blob.url("library/a")).statusCode()).isEqualTo(500);
    }

    @Test
    void upstreamRefusal_passedOn_withoutTheWindow() throws Exception {
        Blob blob = blob("refused", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.status(429).withHeader("Retry-After", "7"), Reply.status(404),
                Reply.ok(blob.bytes));

        var limited = get(blob.url("library/a"));
        // containerd retries a 429 on the same host at once, several times over.
        assertThat(limited.statusCode()).isEqualTo(503);
        assertThat(limited.headers().firstValue("Retry-After")).contains("7");
        var missing = get(blob.url("library/a"));
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(new String(missing.body(), StandardCharsets.UTF_8)).contains("BLOB_UNKNOWN");
        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);
    }

    @ParameterizedTest
    @ValueSource(strings = {"head", "range", "proxy"})
    void upstream429_is503_howeverTheBlobIsAsked(String how) throws Exception {
        Blob blob = blob("limited-" + how, SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.status(429));
        store.usableSpace = how.equals("proxy") ? 0 : 100 * GIB;

        var response = how.equals("head") ? head(blob.url("library/a"))
                : get(blob.url("library/a"), how.equals("range") ? "bytes=10-" : "none");

        assertThat(response.statusCode()).isEqualTo(503);
    }

    @Test
    void head_uncached_noDownload() throws Exception {
        Blob blob = blob("head", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));

        var response = head(blob.url("library/a"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Length")).contains(Integer.toString(SIZE));
        assertThat(response.headers().firstValue("Docker-Content-Digest")).contains(blob.digest.toString());
        assertThat(REGISTRY.requests(blob.path("library/a"))).extracting(FakeRegistry.RecordedRequest::method)
                .containsExactly("HEAD");
        assertNothingStored(blob);
    }

    @Test
    void range_cached_206_withContentRange() throws Exception {
        Blob blob = blob("range-cached", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        get(blob.url("library/a"));

        assertRange(blob, "bytes=10-19", 10, 20);
        assertRange(blob, "bytes=1000-", 1000, SIZE);
        assertRange(blob, "bytes=-5", SIZE - 5, SIZE);
        assertRange(blob, "bytes=5-99999999", 5, SIZE);
        var beyond = get(blob.url("library/a"), "bytes=" + SIZE + "-");
        assertThat(beyond.statusCode()).isEqualTo(416);
        assertThat(beyond.headers().firstValue("Content-Range")).contains("bytes */" + SIZE);
        var ignored = get(blob.url("library/a"), "bytes=0-1,3-4");
        assertThat(ignored.statusCode()).isEqualTo(200);
        assertThat(ignored.body()).isEqualTo(blob.bytes);
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(1);
    }

    @Test
    void range_uncached_forwardedUpstream_nothingStored() throws Exception {
        Blob blob = blob("range-uncached", SIZE);
        byte[] part = java.util.Arrays.copyOfRange(blob.bytes, 100, SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.status(206).withBody(part)
                .withHeader("Content-Range", "bytes 100-" + (SIZE - 1) + "/" + SIZE));

        var response = get(blob.url("library/a"), "bytes=100-");

        assertThat(response.statusCode()).isEqualTo(206);
        assertThat(response.body()).isEqualTo(part);
        assertThat(response.headers().firstValue("Content-Range")).contains("bytes 100-" + (SIZE - 1) + "/" + SIZE);
        assertThat(REGISTRY.headerValues(blob.path("library/a"), "Range")).containsExactly("bytes=100-");
        assertNothingStored(blob);
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 206})
    void range_uncached_answeredWithTheWholeBlob_isStillVerified(int status) throws Exception {
        Blob blob = blob("range-whole-" + status, SIZE);
        Reply reply = Reply.status(status).withBody(blob.bytes).corrupted();
        REGISTRY.stub(blob.path("library/a"), status == 206
                ? reply.withHeader("Content-Range", "bytes 0-" + (SIZE - 1) + "/" + SIZE) : reply);

        assertThatThrownBy(() -> get(blob.url("library/a"), "bytes=0-")).isInstanceOf(IOException.class);

        assertNothingStored(blob);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bytes 0-307199/*", "bytes nonsense", "bytes 5-4/10"})
    void range_206ThatMayBeTheWholeBlob_isVerified(String contentRange) throws Exception {
        Blob blob = blob("maybe-whole " + contentRange, SIZE);
        REGISTRY.stub(blob.path("library/a"),
                Reply.status(206).withBody(blob.bytes).corrupted().withHeader("Content-Range", contentRange));

        assertThatThrownBy(() -> get(blob.url("library/a"), "bytes=0-")).isInstanceOf(IOException.class);

        assertNothingStored(blob);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bytes=10-|bytes nonsense", "bytes=0-99|bytes 0-99/*", "bytes=-100|bytes 0-99/*"})
    void range_206ThatCannotBeToldFromTheWhole_is502ForAPartialRequest(String scenario) throws Exception {
        String[] parts = scenario.split("\\|");
        Blob blob = blob("unprovable " + scenario, SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.status(206)
                .withBody(java.util.Arrays.copyOf(blob.bytes, 100)).withHeader("Content-Range", parts[1]));

        assertThat(get(blob.url("library/a"), parts[0]).statusCode()).isEqualTo(502);
    }

    @Test
    void range_206StartingPastTheFirstByte_passesThroughEvenWithoutATotal() throws Exception {
        Blob blob = blob("open-total", SIZE);
        byte[] part = java.util.Arrays.copyOfRange(blob.bytes, 10, 110);
        REGISTRY.stub(blob.path("library/a"),
                Reply.status(206).withBody(part).withHeader("Content-Range", "bytes 10-109/*"));

        var response = get(blob.url("library/a"), "bytes=10-109");

        assertThat(response.statusCode()).isEqualTo(206);
        assertThat(response.body()).isEqualTo(part);
    }

    @Test
    void bugWhileOpeningTheTempFile_leavesNothingBehind() throws Exception {
        Blob blob = blob("broken-open", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        store.breakOpen = true;

        assertThat(get(blob.url("library/a")).statusCode()).isEqualTo(502);

        assertNothingStored(blob);
    }

    @Test
    void rottenBlobThatCannotBeDeleted_isNotServed() throws Exception {
        Blob blob = blob("undeletable", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        get(blob.url("library/a"));
        rot(blob);
        byte[] rotten = Files.readAllBytes(stored(blob));
        Path directory = stored(blob).getParent();
        var permissions = Files.getPosixFilePermissions(directory);
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeThat(Files.isWritable(directory)).isFalse();

            for (int i = 0; i < 2; i++) {
                var response = get(blob.url("library/a"));
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.body()).isEqualTo(blob.bytes);
            }
            get(blob.url("library/a"), "bytes=0-9");
            assertThat(REGISTRY.headerValues(blob.path("library/a"), "Range")).last().isEqualTo("bytes=0-9");
            assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(4);
            assertThat(stored(blob)).hasBinaryContent(rotten);
        } finally {
            Files.setPosixFilePermissions(directory, permissions);
            Files.delete(stored(blob));
        }
    }

    /** Stored, proxied for lack of space, and passed through as a range. */
    @ParameterizedTest
    @ValueSource(strings = {"store", "proxy", "range"})
    void trickledBlob_failsLikeAnyOtherUpstreamFailure(String path) throws Exception {
        Blob blob = blob("trickle-" + path, 100);
        Reply reply = path.equals("range")
                ? Reply.status(206).withBody(blob.bytes).withHeader("Content-Range", "bytes 10-109/1000")
                : Reply.ok(blob.bytes);
        REGISTRY.stub(blob.path("library/a"), reply.trickled(Duration.ofMillis(20)));
        store.usableSpace = path.equals("proxy") ? 0 : 100 * GIB;
        // Every read of upstream now seems to take 31 s: each gap is allowed, the rate is not.
        clock.step = Duration.ofSeconds(31);

        String range = path.equals("range") ? "bytes=10-" : "none";
        assertThatThrownBy(() -> get(blob.url("library/a"), range)).isInstanceOf(IOException.class);

        clock.step = Duration.ZERO;
        assertThat(get(blob.url("library/a")).statusCode()).isEqualTo(500);
        assertNothingStored(blob);
    }

    @Test
    void trickledManifest_givesUpAfter60s() throws Exception {
        byte[] body = "{\"schemaVersion\":2,\"trickled\":true}".getBytes(StandardCharsets.UTF_8);
        REGISTRY.stub("/v2/library/trickle/manifests/latest", Reply.ok(body)
                .withHeader("Content-Type", "application/vnd.oci.image.manifest.v1+json")
                .withHeader("Docker-Content-Digest", Digest.of(body).toString())
                .trickled(Duration.ofMillis(20)));
        clock.step = Duration.ofSeconds(31);

        assertThat(get("/v2/library/trickle/manifests/latest").statusCode()).isEqualTo(502);
    }

    @Test
    void trickledTokenResponse_stillServesTheCachedTag() throws Exception {
        byte[] body = "{\"schemaVersion\":2,\"token\":true}".getBytes(StandardCharsets.UTF_8);
        String manifest = "/v2/library/slow-token/manifests/latest";
        REGISTRY.stub(manifest, Reply.ok(body)
                .withHeader("Content-Type", "application/vnd.oci.image.manifest.v1+json")
                .withHeader("Docker-Content-Digest", Digest.of(body).toString()));
        assertThat(get(manifest).statusCode()).isEqualTo(200);
        REGISTRY.stub(manifest, Reply.bearerChallenge(REGISTRY.url() + "/slow-token", "fake",
                "repository:library/slow-token:pull"));
        REGISTRY.stub("/slow-token", Reply.ok("{\"token\":\"t\",\"padding\":\"" + "x".repeat(80) + "\"}")
                .trickled(Duration.ofMillis(20)));
        clock.step = Duration.ofSeconds(31);

        var response = get(manifest);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(body);
    }

    @Test
    void insufficientSpace_proxiesWithoutStoring() throws Exception {
        Blob blob = blob("space", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        store.usableSpace = SIZE + GIB - 1;

        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(1);
        assertNothingStored(blob);

        store.usableSpace = SIZE + GIB;
        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);
        assertStored(blob);
    }

    @Test
    void unknownLength_needsOneGiBFreeToBeStored() throws Exception {
        Blob blob = blob("space-chunked", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes).withoutContentLength());
        store.usableSpace = GIB - 1;

        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);

        assertNothingStored(blob);
    }

    @Test
    void insufficientSpace_wrongBytes_stillCut() throws Exception {
        Blob blob = blob("space-wrong", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes).corrupted().withoutContentLength());
        store.usableSpace = 0;

        assertTruncated(blob.url("library/a"), SIZE);

        assertThat(get(blob.url("library/a")).statusCode()).isEqualTo(500);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void writeFailsMidDownload_aborts_afterWindowProxiesWithoutStoring(boolean knownLength) throws Exception {
        Blob blob = blob("write-fails-" + knownLength, SIZE);
        Reply reply = Reply.ok(blob.bytes);
        REGISTRY.stub(blob.path("library/a"), knownLength ? reply : reply.withoutContentLength());
        store.failWritesAfter = SIZE / 2;

        assertTruncated(blob.url("library/a"), SIZE);
        assertNothingStored(blob);
        assertThat(get(blob.url("library/a")).statusCode()).isEqualTo(500);

        store.failWritesAfter = Integer.MAX_VALUE;
        clock.advance(Duration.ofSeconds(60));
        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);
        assertNothingStored(blob);
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(2);

        clock.advance(Duration.ofHours(1));
        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);
        assertStored(blob);
    }

    @Test
    void commitFails_clientStillGetsTheVerifiedBlob_andNoTempFileStays() throws Exception {
        Blob blob = blob("commit-fails", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        store.failCommit = true;

        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);

        assertNothingStored(blob);
        // It could not be written, so from now on it is proxied.
        store.failCommit = false;
        clock.advance(Duration.ofMinutes(59));
        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);
        assertNothingStored(blob);
        // Not for ever: the disk may have been seen to since.
        clock.advance(Duration.ofMinutes(1));
        assertThat(get(blob.url("library/a")).body()).isEqualTo(blob.bytes);
        assertStored(blob);
    }

    @Test
    void cachedBlobThatNoLongerMatchesItsDigest_isFetchedAgain() throws Exception {
        Blob blob = blob("rot", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        get(blob.url("library/a"));
        get(blob.url("library/a"));
        rot(blob);

        var response = get(blob.url("library/a"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(blob.bytes);
        assertStored(blob);
        assertThat(REGISTRY.requests(blob.path("library/a"))).hasSize(2);
    }

    @Test
    void rangeOfADamagedCachedBlob_isForwardedUpstream() throws Exception {
        Blob blob = blob("rot-range", SIZE);
        byte[] part = java.util.Arrays.copyOfRange(blob.bytes, 0, 10);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes),
                Reply.status(206).withBody(part).withHeader("Content-Range", "bytes 0-9/" + SIZE));
        get(blob.url("library/a"));
        rot(blob);

        var response = get(blob.url("library/a"), "bytes=0-9");

        assertThat(response.statusCode()).isEqualTo(206);
        assertThat(response.body()).isEqualTo(part);
        assertNothingStored(blob);
    }

    @Test
    void headOfADamagedCachedBlob_isAnsweredByUpstream() throws Exception {
        Blob blob = blob("rot-head", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        get(blob.url("library/a"));
        Files.write(stored(blob), new byte[10]);

        var response = head(blob.url("library/a"));

        assertThat(response.headers().firstValue("Content-Length")).contains(Integer.toString(SIZE));
        assertNothingStored(blob);
    }

    /** Damage that leaves size and modification time alone gets past the remembered check, not past the full send. */
    @Test
    void damageThatKeepsSizeAndTime_stillNeverCompletesAResponse() throws Exception {
        Blob blob = blob("rot-silent", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        get(blob.url("library/a"));
        get(blob.url("library/a"));
        var modified = Files.getLastModifiedTime(stored(blob));
        rot(blob);
        Files.setLastModifiedTime(stored(blob), modified);

        assertTruncated(blob.url("library/a"), SIZE);

        assertNothingStored(blob);
    }

    @Test
    void cutResponse_isLoggedOnOneLine(CapturedOutput output) throws Exception {
        Blob blob = blob("quiet", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes).corrupted().withoutContentLength());
        String id = "quiet-" + blob.digest.hex();

        abandonAfterEnd(blob.url("library/a"), id);

        assertThat(done(id).await(30, TimeUnit.SECONDS)).isTrue();
        // Tomcat logs after the filter chain has returned.
        Thread.sleep(500);
        assertThat(output.getAll()).doesNotContain(" ERROR ", "No converter", "\tat ");
        assertThat(output.getAll().lines().filter(line -> line.contains("Cutting off the response for " + blob.digest)))
                .hasSize(1);
    }

    private static void rot(Blob blob) throws IOException {
        byte[] rotten = blob.bytes.clone();
        rotten[0] ^= 1;
        var modified = Files.getLastModifiedTime(stored(blob)).toInstant();
        Files.write(stored(blob), rotten);
        // Not left to the file system's clock, whose granularity may be coarser than this test is fast.
        Files.setLastModifiedTime(stored(blob), FileTime.from(modified.plusSeconds(1)));
    }

    /** Reads the whole of a response that is expected to be cut off. */
    private void abandonAfterEnd(String path, String id) throws IOException {
        try (Socket socket = rawGet(path, id)) {
            socket.getInputStream().readAllBytes();
        }
    }

    @Test
    void counter_distinguishesCacheAndUpstreamBytes() throws Exception {
        Blob blob = blob("counter", SIZE);
        REGISTRY.stub(blob.path("library/a"), Reply.ok(blob.bytes));
        double upstream = served("upstream");
        double cache = served("cache");

        get(blob.url("library/a"));
        awaitServed("upstream", upstream + SIZE);
        assertThat(served("cache")).isEqualTo(cache);

        get(blob.url("library/a"));
        get(blob.url("library/a"), "bytes=0-9");
        head(blob.url("library/a"));
        awaitServed("cache", cache + SIZE + 10);
        assertThat(served("upstream")).isEqualTo(upstream + SIZE);
    }

    @Test
    void counter_includesManifestBytes() throws Exception {
        byte[] body = "{\"schemaVersion\":2,\"counted\":true}".getBytes(StandardCharsets.UTF_8);
        String digest = Digest.of(body).toString();
        String type = "application/vnd.oci.image.manifest.v1+json";
        REGISTRY.stub("/v2/library/counted/manifests/latest",
                Reply.ok(body).withHeader("Content-Type", type).withHeader("Docker-Content-Digest", digest));
        double upstream = served("upstream");
        double cache = served("cache");

        get("/v2/library/counted/manifests/latest");
        awaitServed("upstream", upstream + body.length);
        get("/v2/library/counted/manifests/latest");
        get("/v2/library/counted/manifests/" + digest);
        head("/v2/library/counted/manifests/latest");
        awaitServed("cache", cache + 2 * body.length);
        assertThat(served("upstream")).isEqualTo(upstream + body.length);
    }

    private double served(String source) {
        Counter counter = meters.find("woodshed.bytes.served").tags("source", source, "upstream", "docker.io").counter();
        return counter == null ? 0 : counter.count();
    }

    /** The server counts a write after making it, so the client can be a moment ahead of the counter. */
    private void awaitServed(String source, double expected) throws InterruptedException {
        for (int i = 0; i < 1000 && served(source) < expected; i++) {
            Thread.sleep(10);
        }
        assertThat(served(source)).isEqualTo(expected);
    }

    private void assertRange(Blob blob, String range, int from, int to) throws Exception {
        var response = get(blob.url("library/a"), range);
        assertThat(response.statusCode()).isEqualTo(206);
        assertThat(response.headers().firstValue("Content-Range"))
                .contains("bytes " + from + "-" + (to - 1) + "/" + blob.bytes.length);
        assertThat(response.body()).isEqualTo(java.util.Arrays.copyOfRange(blob.bytes, from, to));
    }

    /** The status is 200 but the body ends in an error before {@code size} bytes. */
    private void assertTruncated(String path, int size) throws Exception {
        var response = open(path);
        assertThat(response.statusCode()).isEqualTo(200);
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        try (InputStream body = response.body()) {
            assertThatThrownBy(() -> body.transferTo(received)).isInstanceOf(IOException.class);
        }
        assertThat(received.size()).isLessThan(size);
    }

    private static Path stored(Blob blob) {
        return storage.resolve("blobs/sha256").resolve(blob.digest.hex());
    }

    private static void assertStored(Blob blob) throws IOException {
        assertThat(stored(blob)).hasBinaryContent(blob.bytes);
        assertThat(storage.resolve("tmp")).isEmptyDirectory();
    }

    private static void assertNothingStored(Blob blob) {
        assertThat(stored(blob)).doesNotExist();
        assertThat(storage.resolve("tmp")).isEmptyDirectory();
    }

    private Socket rawGet(String path, String id) throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nX-Done: " + id + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        // The first bytes of the response show that the server has started on it.
        assertThat(socket.getInputStream().readNBytes(12)).asString(StandardCharsets.US_ASCII)
                .isEqualTo("HTTP/1.1 200");
        return socket;
    }

    private static void abandon(Socket socket) throws IOException {
        socket.setSoLinger(true, 0);
        socket.close();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }

    private HttpResponse<InputStream> open(String path) throws Exception {
        return http.send(request(path).build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        return http.send(request(path).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> get(String path, String range) throws Exception {
        return http.send(request(path).header("Range", range).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> head(String path) throws Exception {
        return http.send(request(path).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private record Blob(byte[] bytes, Digest digest) {

        String url(String repository) {
            return "/v2/" + repository + "/blobs/" + digest;
        }

        /** The path on the docker.io fake. */
        String path(String repository) {
            return url(repository);
        }
    }

    /** Distinct content per seed, so tests share neither cache entries nor abort windows. */
    private static Blob blob(String seed, int size) {
        byte[] bytes = new byte[size];
        new Random(seed.hashCode()).nextBytes(bytes);
        return new Blob(bytes, Digest.of(bytes));
    }

    private static FakeRegistry startRegistry() {
        try {
            return FakeRegistry.start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
