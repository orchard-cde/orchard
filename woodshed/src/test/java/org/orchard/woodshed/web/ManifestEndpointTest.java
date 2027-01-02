package org.orchard.woodshed.web;

import org.orchard.woodshed.FakeRegistry;
import org.orchard.woodshed.FakeRegistry.RecordedRequest;
import org.orchard.woodshed.FakeRegistry.Reply;
import org.orchard.woodshed.WoodshedApplication;
import org.orchard.woodshed.store.Digest;
import org.orchard.woodshed.store.ManifestStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(60)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "orchard.woodshed.idle-read-timeout=1s")
class ManifestEndpointTest {

    private static final String OCI = "application/vnd.oci.image.manifest.v1+json";
    private static final String DOCKER = "application/vnd.docker.distribution.manifest.v2+json";
    private static final Duration SILENT = Duration.ofSeconds(3);
    private static final FakeRegistry REGISTRY = startRegistry();

    @TempDir
    static Path storage;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("orchard.woodshed.storage.file.base-path", storage::toString);
        registry.add("orchard.woodshed.upstreams.[docker.io].url", () -> REGISTRY.url().toString());
        registry.add("orchard.woodshed.upstreams.[ghcr.io].url", () -> REGISTRY.url() + "/ghcr");
    }

    @AfterAll
    static void stopRegistry() {
        REGISTRY.close();
    }

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    private ManifestStore manifests;

    @Test
    void v2_root_200() throws Exception {
        assertThat(get("/v2/").statusCode()).isEqualTo(200);
        assertThat(send("HEAD", "/v2/", null).statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void post_returns405(String method) throws Exception {
        var response = send(method, "/v2/library/x/manifests/latest", null);

        assertThat(response.statusCode()).isEqualTo(405);
        assertThat(response.headers().firstValue("Allow")).contains("GET, HEAD");
        assertThat(text(response)).contains("\"code\":\"UNSUPPORTED\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"evil.example.com", "", "DOCKER.IO", "docker.io.evil"})
    void unknownNs_404_andNoUpstreamRequest(String ns) throws Exception {
        int before = REGISTRY.requests().size();

        var response = get("/v2/library/x/manifests/latest?ns=" + ns);

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(text(response)).startsWith("{\"errors\":[{\"code\":\"NAME_UNKNOWN\",\"message\":");
        assertThat(REGISTRY.requests()).hasSize(before);
    }

    @Test
    void ns_selectsTheUpstream() throws Exception {
        byte[] body = manifest("ns");
        upstream("/ghcr/v2/owner/ns/manifests/latest", body, OCI);

        var response = get("/v2/owner/ns/manifests/latest?ns=ghcr.io");

        assertThat(response.body()).isEqualTo(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/v2/library/../etc/manifests/latest",
            "/v2/library/%2e%2e/etc/manifests/latest",
            "/v2/library%2Fubuntu/manifests/latest",
            "/v2/library/ubuntu/manifests/..",
            "/v2/library/ubuntu/manifests/a..b",
            "/v2/library/ubuntu/manifests/%2e%2e",
            "/v2/library/ubuntu/manifests/a%2Fb",
            "/v2/library/ubuntu/manifests/a/b",
            "/v2/library/ubuntu/manifests/.hidden",
            "/v2/library/ubuntu/manifests/sha256:abc",
            "/v2/library/ubuntu/manifests/sha512:abc",
            "/v2/Library/ubuntu/manifests/latest",
            "/v2/library//ubuntu/manifests/latest",
            "/v2/library/ubuntu;x=1/manifests/latest",
            "/v2/library/ubuntu/blobs/latest",
            "/v2/manifests/latest",
            "/v2/_catalog"})
    void traversalRepositoryOrBadRef_rejected_andStorageUntouched(String path) throws Exception {
        int before = REGISTRY.requests().size();
        List<Path> files = files();

        var response = get(path);

        assertThat(response.statusCode()).isIn(400, 404);
        assertThat(REGISTRY.requests()).hasSize(before);
        assertThat(files()).isEqualTo(files);
    }

    @Test
    void overlongRepositoryAndTag_rejected() throws Exception {
        int before = REGISTRY.requests().size();

        assertThat(get("/v2/" + "a/".repeat(200) + "a/manifests/latest").statusCode()).isEqualTo(404);
        assertThat(get("/v2/library/x/manifests/" + "a".repeat(129)).statusCode()).isEqualTo(404);
        assertThat(REGISTRY.requests()).hasSize(before);
    }

    @Test
    void tag_miss_returnsUpstreamBytesExactly_withContentTypeAndDockerContentDigest() throws Exception {
        byte[] body = "{ \"odd\" :  \"spacing\" }\n\n".getBytes(StandardCharsets.UTF_8);
        String path = "/v2/library/miss/manifests/latest";
        upstream(path, body, OCI);

        var response = send("GET", path + "?ns=docker.io", OCI + ", " + DOCKER);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(body);
        assertThat(response.headers().firstValue("Content-Type")).contains(OCI);
        assertThat(response.headers().firstValue("Docker-Content-Digest")).contains(digest(body));
        assertThat(REGISTRY.headerValues(path, "Accept")).containsExactly(OCI + ", " + DOCKER, OCI + ", " + DOCKER);
        assertThat(manifests.findTag("docker.io", "library/miss", "latest")).map(Digest::toString)
                .contains(digest(body));
    }

    @Test
    void tag_hit_sendsOnlyHeadUpstream() throws Exception {
        byte[] body = manifest("hit");
        String path = "/v2/library/hit/manifests/latest";
        upstream(path, body, OCI);
        get(path);
        int before = REGISTRY.requests(path).size();

        var response = get(path);

        assertThat(response.body()).isEqualTo(body);
        assertThat(REGISTRY.requests(path).subList(before, REGISTRY.requests(path).size()))
                .extracting(RecordedRequest::method).containsExactly("HEAD");
    }

    @Test
    void tag_movedUpstream_returnsNewManifest() throws Exception {
        String path = "/v2/library/moved/manifests/latest";
        upstream(path, manifest("moved-1"), OCI);
        get(path);
        upstream(path, manifest("moved-2"), OCI);

        var response = get(path);

        assertThat(response.body()).isEqualTo(manifest("moved-2"));
        assertThat(manifests.findTag("docker.io", "library/moved", "latest")).map(Digest::toString)
                .contains(digest(manifest("moved-2")));
    }

    @Test
    void tag_movedBackToACachedManifest_updatesTheRecord() throws Exception {
        String path = "/v2/library/back/manifests/latest";
        upstream(path, manifest("back-1"), OCI);
        get(path);
        upstream(path, manifest("back-2"), OCI);
        get(path);
        upstream(path, manifest("back-1"), OCI);
        get(path);
        REGISTRY.stub(path, Reply.status(503));

        assertThat(get(path).body()).isEqualTo(manifest("back-1"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 429, 500, 503})
    void tag_upstreamDownOr429Or500_servesCached(int status) throws Exception {
        String path = "/v2/library/down" + status + "/manifests/latest";
        byte[] body = manifest("down" + status);
        upstream(path, body, OCI);
        get(path);
        REGISTRY.stub(path, status == 0 ? Reply.status(200).delayHeaders(SILENT) : Reply.status(status));

        var response = send("GET", path, OCI);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(body);
        assertThat(response.headers().firstValue("Docker-Content-Digest")).contains(digest(body));
    }

    @Test
    void tag_getFailsAfterHead_servesCached() throws Exception {
        String path = "/v2/library/getfails/manifests/latest";
        upstream(path, manifest("getfails-1"), OCI);
        get(path);
        Reply moved = reply(manifest("getfails-2"), OCI);
        REGISTRY.handle(path, request -> request.method().equals("HEAD") ? moved : moved.truncatedAfter(3));

        assertThat(get(path).body()).isEqualTo(manifest("getfails-1"));
    }

    @Test
    void tag_upstreamDown_acceptExcludesCachedType_returnsFailure() throws Exception {
        String path = "/v2/library/accept/manifests/latest";
        upstream(path, manifest("accept"), OCI);
        get(path);
        REGISTRY.stub(path, Reply.status(200).delayHeaders(SILENT));

        var response = send("GET", path, DOCKER);

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(text(response)).contains("\"code\":\"MANIFEST_UNKNOWN\"");
    }

    @Test
    void tag_upstream429_nothingCached_is503WithRetryAfter() throws Exception {
        String path = "/v2/library/limited/manifests/latest";
        REGISTRY.stub(path, Reply.status(429).withHeader("Retry-After", "7"));

        var response = get(path);

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).contains("7");
    }

    @Test
    void digest_upstream429_uncached_is503() throws Exception {
        String path = "/v2/library/limited/manifests/" + digest(manifest("limited-digest"));
        REGISTRY.stub(path, Reply.status(429));

        assertThat(get(path).statusCode()).isEqualTo(503);
    }

    @Test
    void tag_upstream404_404_evenWhenCached() throws Exception {
        String path = "/v2/library/gone/manifests/latest";
        upstream(path, manifest("gone"), OCI);
        get(path);
        REGISTRY.stub(path, Reply.status(404));

        var response = get(path);

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(text(response)).contains("\"code\":\"MANIFEST_UNKNOWN\"");
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403})
    void upstreamRefusal_passesStatusWithoutChallenge(int status) throws Exception {
        String path = "/v2/library/refused" + status + "/manifests/latest";
        upstream(path, manifest("refused" + status), OCI);
        get(path);
        REGISTRY.stub(path, Reply.status(status).withHeader("WWW-Authenticate", "Basic realm=\"x\""));

        var response = get(path);

        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
    }

    @Test
    void digest_uncached_fetchedVerifiedAndStored() throws Exception {
        byte[] body = manifest("bydigest");
        String path = "/v2/library/bydigest/manifests/" + digest(body);
        REGISTRY.stub(path, Reply.ok(body).withHeader("Content-Type", OCI));

        assertThat(get(path).body()).isEqualTo(body);
        assertThat(manifests.find(Digest.parse(digest(body)).orElseThrow())).isPresent();
    }

    @Test
    void digest_cached_noUpstreamRequest() throws Exception {
        byte[] body = manifest("cached");
        upstream("/v2/library/cached/manifests/latest", body, OCI);
        get("/v2/library/cached/manifests/latest");
        int before = REGISTRY.requests().size();

        var response = get("/v2/library/cached/manifests/" + digest(body));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(body);
        assertThat(response.headers().firstValue("Content-Type")).contains(OCI);
        assertThat(REGISTRY.requests()).hasSize(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fetchedManifestDigestMismatch_502_andNotCached(boolean byTag) throws Exception {
        String repository = "library/mismatch" + byTag;
        byte[] body = manifest("mismatch" + byTag);
        String path = "/v2/" + repository + "/manifests/" + (byTag ? "latest" : digest(body));
        REGISTRY.stub(path, reply(body, OCI).corrupted());
        List<Path> files = files();

        var response = get(path);

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(files()).isEqualTo(files);
    }

    @Test
    void tag_movedToAManifestThatFailsVerification_502_notTheStaleOne() throws Exception {
        String path = "/v2/library/corruptmove/manifests/latest";
        upstream(path, manifest("corruptmove-1"), OCI);
        get(path);
        REGISTRY.stub(path, reply(manifest("corruptmove-2"), OCI).corrupted());

        assertThat(get(path).statusCode()).isEqualTo(502);
    }

    @Test
    void tag_withoutDockerContentDigest_502_andNotCached() throws Exception {
        String path = "/v2/library/nodigest/manifests/latest";
        REGISTRY.stub(path, Reply.ok(manifest("nodigest")).withHeader("Content-Type", OCI));
        List<Path> files = files();

        assertThat(get(path).statusCode()).isEqualTo(502);
        assertThat(files()).isEqualTo(files);
    }

    @Test
    void manifestOverTheSizeLimit_502_andNotCached() throws Exception {
        String path = "/v2/library/huge/manifests/latest";
        upstream(path, new byte[4 * 1024 * 1024 + 1], OCI);
        List<Path> files = files();

        assertThat(get(path).statusCode()).isEqualTo(502);
        assertThat(files()).isEqualTo(files);
    }

    @Test
    void manifestAtTheSizeLimit_isServed() throws Exception {
        String path = "/v2/library/full/manifests/latest";
        byte[] body = new byte[4 * 1024 * 1024];
        upstream(path, body, OCI);

        assertThat(get(path).body()).isEqualTo(body);
    }

    @Test
    void saveFailure_stillReturnsTheManifest_keepsTheTagRecord_andLeavesNoTempFiles() throws Exception {
        String path = "/v2/library/unsaved/manifests/latest";
        upstream(path, manifest("unsaved-1"), OCI);
        get(path);
        byte[] body = manifest("unsaved-2");
        upstream(path, body, OCI);
        // A directory where the body file belongs makes the move into the store fail.
        Path blocked = storage.resolve("manifests/sha256/" + digest(body).substring(7));
        Files.createDirectories(blocked.resolve("occupied"));

        var response = get(path);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(body);
        assertThat(manifests.findTag("docker.io", "library/unsaved", "latest")).map(Digest::toString)
                .contains(digest(manifest("unsaved-1")));
        try (var temps = Files.list(storage.resolve("tmp"))) {
            assertThat(temps).isEmpty();
        }
    }

    @Test
    void repeatedAcceptLines_areAllForwarded_andAllCountForTheFallback() throws Exception {
        String path = "/v2/library/twoaccepts/manifests/latest";
        byte[] body = manifest("twoaccepts");
        upstream(path, body, OCI);
        // The cached type is on the second line.
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Accept", DOCKER)
                .header("Accept", OCI)
                .build();

        assertThat(http.send(request, HttpResponse.BodyHandlers.ofByteArray()).statusCode()).isEqualTo(200);
        assertThat(REGISTRY.requests(path)).extracting(RecordedRequest::method).containsExactly("HEAD", "GET");
        assertThat(REGISTRY.headerValues(path, "Accept")).containsExactly(DOCKER + ", " + OCI, DOCKER + ", " + OCI);

        REGISTRY.stub(path, Reply.status(503));
        var fallback = http.send(request, HttpResponse.BodyHandlers.ofByteArray());

        assertThat(fallback.statusCode()).isEqualTo(200);
        assertThat(fallback.body()).isEqualTo(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"400", "404", "204", "not-json", "no-token", "bad-token"})
    void unusableTokenAnswer_502_notTheStaleOne(String kind) throws Exception {
        String path = "/v2/library/token-" + kind + "/manifests/latest";
        upstream(path, manifest("token-" + kind), OCI);
        get(path);
        String token = "/token/" + kind;
        challenge(path, REGISTRY.url() + token, kind);
        REGISTRY.stub(token, switch (kind) {
            case "not-json" -> Reply.ok("<html>");
            case "no-token" -> Reply.ok("{}");
            case "bad-token" -> Reply.ok("{\"token\":\"a b\"}");
            default -> Reply.status(Integer.parseInt(kind));
        });

        var response = get(path);

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(REGISTRY.requests(token)).isNotEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"429", "503", "silent", "refused-connection"})
    void unavailableTokenEndpoint_servesCached(String kind) throws Exception {
        String path = "/v2/library/tokendown-" + kind + "/manifests/latest";
        byte[] body = manifest("tokendown-" + kind);
        upstream(path, body, OCI);
        get(path);
        String token = "/tokendown/" + kind;
        String realm = kind.equals("refused-connection") ? "http://127.0.0.1:1/token" : REGISTRY.url() + token;
        challenge(path, realm, "down-" + kind);
        if (!kind.equals("refused-connection")) {
            REGISTRY.stub(token, kind.equals("silent")
                    ? Reply.status(200).delayHeaders(SILENT) : Reply.status(Integer.parseInt(kind)));
        }

        var response = get(path);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://elsewhere/x", "loop", "http://[bad"})
    void unusableRedirect_502_notTheStaleOne(String location) throws Exception {
        String path = "/v2/library/redirect" + location.length() + "/manifests/latest";
        upstream(path, manifest("redirect" + location.length()), OCI);
        get(path);
        REGISTRY.stub(path, Reply.redirect(location.equals("loop") ? path : location));

        assertThat(get(path).statusCode()).isEqualTo(502);
    }

    @Test
    void digest_uncached_upstreamUnreachable_502() throws Exception {
        String path = "/v2/library/unreachable/manifests/" + digest(manifest("unreachable"));
        REGISTRY.stub(path, Reply.status(200).delayHeaders(SILENT));

        var response = get(path);

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(text(response)).contains("\"code\":\"MANIFEST_UNKNOWN\"");
    }

    @Test
    void cachedManifestThatNoLongerMatchesItsDigest_isFetchedAgain() throws Exception {
        byte[] body = manifest("rotten");
        String tag = "/v2/library/rotten/manifests/latest";
        upstream(tag, body, OCI);
        get(tag);
        Path stored = storage.resolve("manifests/sha256/" + digest(body).substring(7));
        Files.writeString(stored, "rot");
        String byDigest = "/v2/library/rotten/manifests/" + digest(body);
        REGISTRY.stub(byDigest, reply(body, OCI));

        assertThat(get(byDigest).body()).isEqualTo(body);
        assertThat(REGISTRY.requests(byDigest)).hasSize(1);
        assertThat(Files.readAllBytes(stored)).isEqualTo(body);
    }

    @Test
    void cachedManifestThatNoLongerMatchesItsDigest_isNotServedStale() throws Exception {
        byte[] body = manifest("rotten-stale");
        String path = "/v2/library/rottenstale/manifests/latest";
        upstream(path, body, OCI);
        get(path);
        Files.writeString(storage.resolve("manifests/sha256/" + digest(body).substring(7)), "rot");
        REGISTRY.stub(path, Reply.status(503));

        assertThat(get(path).statusCode()).isEqualTo(503);
    }

    @Test
    void head_returnsHeadersWithoutBody() throws Exception {
        byte[] body = manifest("head");
        upstream("/v2/library/head/manifests/latest", body, OCI);

        var response = send("HEAD", "/v2/library/head/manifests/latest", OCI);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
        assertThat(response.headers().firstValue("Content-Type")).contains(OCI);
        assertThat(response.headers().firstValueAsLong("Content-Length")).hasValue(body.length);
        assertThat(response.headers().firstValue("Docker-Content-Digest")).contains(digest(body));
    }

    @Test
    void afterRestart_taggedManifestServedWithUpstreamDown() throws Exception {
        byte[] body = manifest("restart");
        String path = "/v2/library/restart/manifests/latest";
        upstream(path, body, OCI);
        get(path);

        // A second application on the same storage, with nothing listening at its upstream.
        try (var restarted = new SpringApplicationBuilder(WoodshedApplication.class).run(
                "--server.port=0",
                "--orchard.woodshed.storage.file.base-path=" + storage,
                "--orchard.woodshed.upstreams.[docker.io].url=http://127.0.0.1:1")) {
            String restartedPort = restarted.getEnvironment().getProperty("local.server.port");
            var response = http.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + restartedPort + path)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(body);
        }
    }

    /** Makes {@code path} demand a token from {@code realm}; the scope is per test, so none is cached. */
    private static void challenge(String path, String realm, String scope) {
        REGISTRY.stub(path, Reply.bearerChallenge(realm, "fake", "repository:" + scope + ":pull"));
    }

    private HttpResponse<byte[]> get(String path) throws IOException, InterruptedException {
        return send("GET", path, null);
    }

    private HttpResponse<byte[]> send(String method, String path, String accept)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (accept != null) {
            request.header("Accept", accept);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void upstream(String path, byte[] body, String mediaType) {
        REGISTRY.stub(path, reply(body, mediaType));
    }

    private static Reply reply(byte[] body, String mediaType) {
        return Reply.ok(body).withHeader("Content-Type", mediaType).withHeader("Docker-Content-Digest", digest(body));
    }

    private static byte[] manifest(String name) {
        return ("{\"name\":\"" + name + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static String digest(byte[] body) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(HttpResponse<byte[]> response) {
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private static List<Path> files() throws IOException {
        try (var walk = Files.walk(storage)) {
            return walk.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private static FakeRegistry startRegistry() {
        try {
            return FakeRegistry.start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
