package org.orchard.woodshed.upstream;

import org.orchard.woodshed.FakeRegistry;
import org.orchard.woodshed.FakeRegistry.RecordedRequest;
import org.orchard.woodshed.FakeRegistry.Reply;
import org.orchard.woodshed.config.WoodshedProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.springframework.util.unit.DataSize;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class UpstreamClientTest {

    private static final Duration IDLE = Duration.ofMillis(500);
    private static final Duration LIMIT = Duration.ofSeconds(5);
    private static final String PATH = "/v2/library/ubuntu/blobs/sha256:abc";
    private static final String SCOPE = "repository:library/ubuntu:pull";

    private final MutableClock clock = new MutableClock();
    private FakeRegistry registry;
    private UpstreamClient client;

    @BeforeEach
    void start() throws IOException {
        registry = FakeRegistry.start();
        client = clientFor(registry.url());
    }

    @AfterEach
    void stop() {
        client.close();
        registry.close();
    }

    private UpstreamClient clientFor(URI url) {
        return new UpstreamClient(new WoodshedProperties(null,
                Map.of("docker.io", new WoodshedProperties.Upstream(url)), Duration.ofSeconds(2), IDLE, 256,
                Duration.ofSeconds(60), Duration.ofHours(24), DataSize.ofMegabytes(1),
                DataSize.ofGigabytes(1), Duration.ofSeconds(60), 1024, Duration.ofHours(1), DataSize.ofKilobytes(64), DataSize.ofKilobytes(64), DataSize.ofKilobytes(64)),
                clock);
    }

    private UpstreamResponse get(Map<String, String> headers) throws IOException, InterruptedException {
        return client.exchange("docker.io", "GET", "library/ubuntu", "blobs/sha256:abc", headers);
    }

    private UpstreamResponse get() throws IOException, InterruptedException {
        return get(Map.of());
    }

    @Test
    void exchange_trickledTokenBody_givesUpAfter60s_asATransportTimeout() {
        requireToken("t");
        registry.stub("/token", Reply.ok("{\"token\":\"t\",\"padding\":\"" + "x".repeat(80) + "\"}")
                .trickled(Duration.ofMillis(20)));
        // Every read now seems to take 31 s.
        clock.step = Duration.ofSeconds(31);

        // Not an UnusableResponseException: a cached tag may still stand in.
        assertThatThrownBy(this::status).isExactlyInstanceOf(HttpTimeoutException.class);
    }

    private String fetch() throws IOException, InterruptedException {
        try (UpstreamResponse response = get()) {
            assertThat(response.status()).isEqualTo(200);
            return new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private int status() throws IOException, InterruptedException {
        try (UpstreamResponse response = get()) {
            return response.status();
        }
    }

    private Reply challenge() {
        return Reply.bearerChallenge(registry.url() + "/token", "registry.test", SCOPE);
    }

    /** Protects PATH so that only the given token is accepted. */
    private void requireToken(String token) {
        registry.handle(PATH, request -> ("Bearer " + token).equals(request.header("Authorization"))
                ? Reply.ok("layer")
                : challenge());
    }

    private void issue(String json) {
        registry.stub("/token", Reply.ok(json));
    }

    private int tokenRequests() {
        return registry.requests("/token").size();
    }

    @Test
    void exchange_followsBearerChallenge() throws Exception {
        requireToken("t1");
        issue("{\"token\":\"t1\"}");

        assertThat(fetch()).isEqualTo("layer");

        RecordedRequest token = registry.requests("/token").getFirst();
        assertThat(URLDecoder.decode(token.query(), StandardCharsets.UTF_8))
                .contains("service=registry.test", "scope=" + SCOPE);
        assertThat(token.header("Authorization")).isNull();
        assertThat(registry.headerValues(PATH, "Authorization")).containsExactly(null, "Bearer t1");
    }

    @Test
    void exchange_acceptsAccessTokenField() throws Exception {
        requireToken("t1");
        issue("{\"access_token\":\"t1\"}");

        assertThat(fetch()).isEqualTo("layer");
    }

    @Test
    void exchange_reusesTokenUntilExpiry() throws Exception {
        requireToken("t1");
        issue("{\"token\":\"t1\",\"expires_in\":300}");

        fetch();
        clock.advance(Duration.ofSeconds(299));
        fetch();
        assertThat(tokenRequests()).isEqualTo(1);
        assertThat(registry.requests(PATH)).hasSize(3);

        clock.advance(Duration.ofSeconds(2));
        fetch();
        assertThat(tokenRequests()).isEqualTo(2);
        // The expired token is not sent: the request goes out bare and is challenged again.
        assertThat(registry.headerValues(PATH, "Authorization").get(3)).isNull();
    }

    @Test
    void exchange_tokenWithoutExpiresIn_lasts60Seconds() throws Exception {
        requireToken("t1");
        issue("{\"token\":\"t1\"}");

        fetch();
        clock.advance(Duration.ofSeconds(59));
        fetch();
        assertThat(tokenRequests()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(2));
        fetch();
        assertThat(tokenRequests()).isEqualTo(2);
    }

    @Test
    void exchange_401WithCachedToken_refetchesOnce() throws Exception {
        requireToken("t1");
        issue("{\"token\":\"t1\",\"expires_in\":300}");
        fetch();

        requireToken("t2");
        issue("{\"token\":\"t2\",\"expires_in\":300}");
        assertThat(fetch()).isEqualTo("layer");
        assertThat(tokenRequests()).isEqualTo(2);

        requireToken("never-issued");
        assertThat(status()).isEqualTo(401);
        assertThat(tokenRequests()).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 429, 503})
    void exchange_tokenEndpointRefusal_isReturnedAsTheResponse(int refusal) throws Exception {
        registry.stub(PATH, challenge());
        registry.stub("/token", Reply.status(refusal));

        assertThat(status()).isEqualTo(refusal);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "not json", "{\"token\":\"\"}"})
    void exchange_unusableTokenResponse_throws(String body) {
        registry.stub(PATH, challenge());
        issue(body);

        assertThatThrownBy(this::get).isInstanceOf(IOException.class);
    }

    @Test
    void exchange_tokenEndpoint404_throwsRatherThanReportingTheContentMissing() {
        registry.stub(PATH, challenge());

        assertThatThrownBy(this::get).isInstanceOf(IOException.class);
    }

    @Test
    void exchange_redirectToOtherHost_dropsAuthorization() throws Exception {
        try (FakeRegistry cdn = FakeRegistry.start()) {
            cdn.stub("/data", Reply.ok("from cdn"));
            registry.handle(PATH, request -> request.header("Authorization") == null
                    ? challenge()
                    : Reply.redirect(cdn.url() + "/data?sig=1"));
            issue("{\"token\":\"t1\"}");

            assertThat(fetch()).isEqualTo("from cdn");

            RecordedRequest redirected = cdn.requests("/data").getFirst();
            assertThat(redirected.header("Authorization")).isNull();
            assertThat(redirected.query()).isEqualTo("sig=1");
        }
    }

    @Test
    void exchange_redirectOnSameHost_keepsAuthorization() throws Exception {
        registry.handle(PATH, request -> request.header("Authorization") == null
                ? challenge()
                : Reply.redirect("/data"));
        registry.stub("/data", Reply.ok("moved"));
        issue("{\"token\":\"t1\"}");

        assertThat(fetch()).isEqualTo("moved");
        assertThat(registry.headerValues("/data", "Authorization")).containsExactly("Bearer t1");
    }

    @Test
    void exchange_challengeFromRedirectTarget_isNotAnswered() throws Exception {
        try (FakeRegistry cdn = FakeRegistry.start()) {
            cdn.stub("/data", Reply.bearerChallenge(cdn.url() + "/token", "cdn", SCOPE));
            registry.stub(PATH, Reply.redirect(cdn.url() + "/data"));

            assertThat(status()).isEqualTo(401);
            assertThat(cdn.requests("/token")).isEmpty();
        }
    }

    @Test
    void exchange_followsAShortRedirectChain() throws Exception {
        registry.stub(PATH, Reply.redirect("/hop1"));
        registry.stub("/hop1", Reply.redirect("/hop2"));
        registry.stub("/hop2", Reply.ok("end"));
        assertThat(fetch()).isEqualTo("end");
    }

    @Test
    void exchange_redirectLoopEndsAtTheJdkLimitWithTheRedirectStatus() throws Exception {
        // The JDK follows a fixed number of hops, then returns the 3xx; the caller sees a non-200 status.
        registry.stub(PATH, Reply.redirect("/loop"));
        registry.stub("/loop", Reply.redirect("/loop"));
        try (UpstreamResponse response = get()) {
            assertThat(response.status()).isBetween(300, 399);
        }
    }

    @Test
    void exchange_redirectWithoutLocationIsUnusable_notAPlainTransportError() {
        registry.stub(PATH, Reply.status(307));
        assertThatThrownBy(this::get).isInstanceOf(UnusableResponseException.class);
    }

    @Test
    void exchange_redirectWithMalformedLocationIsUnusable() {
        registry.stub(PATH, Reply.status(307).withHeader("Location", "http://[bad"));
        assertThatThrownBy(this::get).isInstanceOf(UnusableResponseException.class);
    }

    @Test
    void resolveTarget_refusesDowngradeAndOtherSchemes() throws Exception {
        URI secure = URI.create("https://registry.test/v2/");

        assertThat(UpstreamClient.resolveTarget(secure, "/x")).hasToString("https://registry.test/x");
        assertThatThrownBy(() -> UpstreamClient.resolveTarget(secure, "http://registry.test/x"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> UpstreamClient.resolveTarget(secure, "file:///etc/passwd"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> UpstreamClient.resolveTarget(secure, "https://bad host/"))
                .isInstanceOf(IOException.class);
    }

    @Test
    void exchange_stalledHeaders_throwsWithinIdleTimeout() {
        registry.stub(PATH, Reply.ok("late").delayHeaders(Duration.ofSeconds(20)));
        long start = System.nanoTime();

        assertThatThrownBy(this::get).isInstanceOf(HttpTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(IDLE.minusMillis(50), LIMIT);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exchange_stalledBody_readThrowsWithinIdleTimeout(boolean chunked) throws Exception {
        Reply stalled = Reply.ok("0123456789").stallAfter(4);
        registry.stub(PATH, chunked ? stalled.withoutContentLength() : stalled);

        try (UpstreamResponse response = get()) {
            InputStream body = response.body();
            assertThat(body.readNBytes(4)).asString(StandardCharsets.UTF_8).isEqualTo("0123");
            long start = System.nanoTime();

            assertThatThrownBy(body::read).isInstanceOf(HttpTimeoutException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(IDLE.minusMillis(50), LIMIT);
            // A later read must not report a clean end of a body that was cut off.
            assertThatThrownBy(body::read).isInstanceOf(IOException.class);
        }
    }

    @Test
    void exchange_slowReader_isNotTimedOut() throws Exception {
        registry.stub(PATH, Reply.ok("0123456789"));

        try (UpstreamResponse response = get()) {
            assertThat(response.body().read()).isEqualTo('0');
            Thread.sleep(IDLE.multipliedBy(2));
            assertThat(response.body().readAllBytes()).hasSize(9);
        }
    }

    @Test
    void exchange_bodyArrivingWithShortGaps_outlastsTheIdleTimeout() throws Exception {
        // Ten gaps of under half the timeout, adding up to three times the timeout.
        registry.stub(PATH, Reply.ok("0123456789").trickled(Duration.ofMillis(150)));
        long start = System.nanoTime();

        assertThat(fetch()).isEqualTo("0123456789");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(IDLE.multipliedBy(2));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exchange_truncatedBody_readThrows(boolean chunked) throws Exception {
        Reply truncated = Reply.ok("0123456789").truncatedAfter(4);
        registry.stub(PATH, chunked ? truncated.withoutContentLength() : truncated);

        try (UpstreamResponse response = get()) {
            assertThatThrownBy(() -> response.body().readAllBytes()).isInstanceOf(IOException.class);
        }
    }

    @Test
    void exchange_omittedContentLength_deliversTheWholeBody() throws Exception {
        registry.stub(PATH, Reply.ok("layer").withoutContentLength());

        try (UpstreamResponse response = get()) {
            assertThat(response.headers().firstValue("Content-Length")).isEmpty();
            assertThat(response.body().readAllBytes()).hasSize(5);
        }
    }

    @Test
    void exchange_head_returnsHeadersAndNoBody() throws Exception {
        registry.stub(PATH, Reply.ok("layer").withHeader("Docker-Content-Digest", "sha256:abc"));

        try (UpstreamResponse response =
                client.exchange("docker.io", "HEAD", "library/ubuntu", "blobs/sha256:abc", Map.of())) {
            assertThat(response.headers().firstValueAsLong("Content-Length")).hasValue(5);
            assertThat(response.headers().firstValue("docker-content-digest")).hasValue("sha256:abc");
            assertThat(response.body().readAllBytes()).isEmpty();
        }
        assertThat(registry.requests(PATH).getFirst().method()).isEqualTo("HEAD");
    }

    @Test
    void exchange_forwardsAcceptAndRange() throws Exception {
        registry.stub(PATH, Reply.status(206).withBody("ay".getBytes(StandardCharsets.UTF_8)));

        try (UpstreamResponse response = get(Map.of("Accept", "application/vnd.oci.image.index.v1+json",
                "Range", "bytes=1-2"))) {
            assertThat(response.status()).isEqualTo(206);
        }

        RecordedRequest request = registry.requests(PATH).getFirst();
        assertThat(request.header("Accept")).isEqualTo("application/vnd.oci.image.index.v1+json");
        assertThat(request.header("Range")).isEqualTo("bytes=1-2");
    }

    @Test
    void exchange_neverForwardsCallerCredentials() throws Exception {
        registry.stub(PATH, Reply.ok("layer"));

        get(Map.of("authorization", "Basic c2VjcmV0", "Cookie", "a=b", "Proxy-Authorization", "Basic eA==")).close();

        RecordedRequest request = registry.requests(PATH).getFirst();
        assertThat(request.header("Authorization")).isNull();
        assertThat(request.header("Cookie")).isNull();
        assertThat(request.header("Proxy-Authorization")).isNull();
    }

    @Test
    void exchange_unconfiguredUpstream_isRefused() {
        assertThatThrownBy(() -> client.exchange("evil.test", "GET", "a", "blobs/sha256:abc", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(registry.requests()).isEmpty();
    }

    @Test
    void exchange_connectFailure_throwsIOException() throws Exception {
        URI closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = URI.create("http://127.0.0.1:" + socket.getLocalPort());
        }
        try (UpstreamClient unreachable = clientFor(closed)) {
            assertThatThrownBy(() -> unreachable.exchange("docker.io", "GET", "a", "blobs/sha256:abc", Map.of()))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void fakeRegistry_servesAStalledRequestAndOthersAtTheSameTime() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        registry.stub(PATH, Reply.ok("0123456789").stallAfter(4, release), Reply.ok("second"));

        try (UpstreamResponse first = get()) {
            assertThat(fetch()).isEqualTo("second");
            release.countDown();
            assertThat(first.body().readAllBytes()).hasSize(10);
        }
    }

    @Test
    void exchange_manyRepositoriesAndScopes_keepsTheCachesBounded() throws Exception {
        issue("{\"token\":\"t1\",\"expires_in\":300}");
        for (int i = 0; i < 400; i++) {
            String path = "/v2/repo" + i + "/blobs/sha256:abc";
            Reply challenge = Reply.bearerChallenge(registry.url() + "/token", "registry.test", "repository:repo" + i);
            registry.handle(path, request -> request.header("Authorization") == null ? challenge : Reply.ok("x"));
            client.exchange("docker.io", "GET", "repo" + i, "blobs/sha256:abc", Map.of()).close();
        }

        assertThat(client.cacheEntries()).isLessThanOrEqualTo(512);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\\r\\nb", "a\\u0000b", "a b", "t\\u00e9"})
    void exchange_tokenUnfitForAHeader_throwsIOExceptionAndIsNotCached(String token) throws Exception {
        requireToken("good");
        issue("{\"token\":\"" + token + "\",\"expires_in\":300}");
        assertThatThrownBy(this::get).isInstanceOf(IOException.class);

        issue("{\"token\":\"good\"}");
        assertThat(fetch()).isEqualTo("layer");
    }

    @Test
    void exchange_tokenRefusal_passesOnOnlyStatusAndRetryAfter() throws Exception {
        registry.stub(PATH, challenge());
        registry.stub("/token", Reply.status(429)
                .withBody("account details".getBytes(StandardCharsets.UTF_8))
                .withHeader("Retry-After", "30")
                .withHeader("Set-Cookie", "session=secret"));

        try (UpstreamResponse response = get()) {
            assertThat(response.status()).isEqualTo(429);
            assertThat(response.headers().map()).containsOnlyKeys("retry-after");
            assertThat(response.headers().firstValue("Retry-After")).hasValue("30");
            assertThat(response.body().readAllBytes()).isEmpty();
        }
    }

    @Test
    void exchange_readAfterTheClientIsClosed_throwsIOException() throws Exception {
        registry.stub(PATH, Reply.ok("layer"));

        try (UpstreamResponse response = get()) {
            client.close();
            assertThatThrownBy(() -> response.body().read()).isInstanceOf(IOException.class);
        }
    }

    private static final class MutableClock extends Clock {

        /** Added on every reading, so that whatever is timed appears to take this long. */
        private volatile Duration step = Duration.ZERO;

        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public Instant instant() {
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
}
