package org.orchard.api.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AcornBinariesTest {

    private static final byte[] AMD64 = "released-amd64".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ARM64 = "released-arm64".getBytes(StandardCharsets.UTF_8);
    private static final String AMD64_PATH = "/dl/v1.2.3/orchard-acorn-linux-amd64";

    @TempDir
    Path tmp;

    private final Map<String, byte[]> assets = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean stall;
    private HttpServer server;
    private AcornProperties properties;
    private Path cache;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(path);
            if (stall) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = assets.get(path);
            if (path.startsWith("/redirect/")) {
                exchange.getResponseHeaders().add("Location", path.substring("/redirect".length()));
                exchange.sendResponseHeaders(302, -1);
            } else if (body == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        assets.put(AMD64_PATH, AMD64);
        assets.put("/dl/v1.2.3/orchard-acorn-linux-arm64", ARM64);
        properties = new AcornProperties();
        properties.setDownloadBaseUrl(base("/dl"));
        cache = tmp.resolve("cache");
    }

    @AfterEach
    void stopServer() {
        release.countDown();
        server.stop(0);
    }

    private String base(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private AcornBinaries binaries(String version) {
        return new AcornBinaries(properties,
            new AcornBinaries.Release(version, Map.of("amd64", sha256(AMD64), "arm64", sha256(ARM64))), cache);
    }

    private Path cached(String arch) {
        return cache.resolve("1.2.3/orchard-acorn-linux-" + arch);
    }

    @Test
    void downloadsTheReleaseAssetOfItsVersion_followingRedirects_andCachesIt() {
        properties.setDownloadBaseUrl(base("/redirect/dl/"));

        assertThat(binaries("1.2.3").get("amd64")).isEqualTo(AMD64);

        assertThat(requests).containsExactly("/redirect" + AMD64_PATH, AMD64_PATH);
        assertThat(cached("amd64")).hasBinaryContent(AMD64);
        assertThat(cached("amd64").getParent().toFile().list()).containsExactly("orchard-acorn-linux-amd64");
    }

    @Test
    void aCachedBinaryNeedsNoNetwork() {
        binaries("1.2.3").get("amd64");
        requests.clear();

        assertThat(binaries("1.2.3").get("amd64")).isEqualTo(AMD64);
        assertThat(requests).isEmpty();
    }

    @Test
    void aChecksumMismatchIsRefused_andNotCached() {
        assets.put(AMD64_PATH, "tampered".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> binaries("1.2.3").get("amd64"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("checksum mismatch")
            .hasMessageContaining(sha256(AMD64));
        assertThat(cached("amd64")).doesNotExist();
    }

    @Test
    void aTamperedCacheIsDownloadedAgain() throws IOException {
        Files.createDirectories(cached("amd64").getParent());
        Files.writeString(cached("amd64"), "tampered");

        assertThat(binaries("1.2.3").get("amd64")).isEqualTo(AMD64);
        assertThat(cached("amd64")).hasBinaryContent(AMD64);
    }

    @Test
    void aTamperedCacheIsNeverServed() throws IOException {
        Files.createDirectories(cached("amd64").getParent());
        Files.writeString(cached("amd64"), "tampered");
        assets.clear();

        assertThatThrownBy(() -> binaries("1.2.3").get("amd64"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("HTTP 404")
            .hasMessageContaining("ORCHARD_ACORN_BINARY_DIR");
    }

    @Test
    void aFailedDownloadIsRetriedAtTheNextUse() {
        assets.remove(AMD64_PATH);
        AcornBinaries binaries = binaries("1.2.3");
        assertThatThrownBy(() -> binaries.get("amd64")).isInstanceOf(IllegalStateException.class);

        assets.put(AMD64_PATH, AMD64);

        assertThat(binaries.get("amd64")).isEqualTo(AMD64);
    }

    @Test
    void anUnwritableCacheStillServesTheVerifiedDownload_once() throws IOException {
        Files.writeString(cache, "a file where the cache directory belongs");
        AcornBinaries binaries = binaries("1.2.3");

        assertThat(binaries.get("amd64")).isEqualTo(AMD64);
        assertThat(binaries.get("amd64")).isEqualTo(AMD64);
        assertThat(requests).hasSize(1);
    }

    @Test
    void anOperatorDirectoryIsReadInsteadOfDownloading_unchecked() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("own"));
        Files.writeString(dir.resolve("orchard-acorn-linux-arm64"), "my own build");
        properties.setBinaryDir(dir.toString());

        assertThat(binaries("1.2.3").get("arm64")).asString(StandardCharsets.UTF_8).isEqualTo("my own build");
        assertThatThrownBy(() -> binaries("1.2.3").get("amd64"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("ORCHARD_ACORN_BINARY_DIR")
            .hasMessageContaining(dir.resolve("orchard-acorn-linux-amd64").toString());
        assertThat(requests).isEmpty();
    }

    @Test
    void aSnapshotHasNoReleaseToDownloadFrom() {
        properties.setDownloadBaseUrl(AcornProperties.DEFAULT_DOWNLOAD_BASE_URL);

        assertThatThrownBy(() -> binaries("0.1.0-SNAPSHOT").get("amd64"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no release")
            .hasMessageContaining("ORCHARD_ACORN_BINARY_DIR");
    }

    @Test
    void startupFetchesBothArchitecturesWithoutBlocking() throws InterruptedException {
        stall = true;

        Thread fetch = binaries("1.2.3").prefetch();
        assertThat(fetch.isAlive()).isTrue();
        release.countDown();

        assertThat(fetch.join(Duration.ofSeconds(30))).isTrue();
        assertThat(cached("amd64")).hasBinaryContent(AMD64);
        assertThat(cached("arm64")).hasBinaryContent(ARM64);
    }

    @Test
    void aGroveStartJoinsTheFetchInFlight_ratherThanDownloadingTwice() throws Exception {
        stall = true;
        AcornBinaries binaries = binaries("1.2.3");
        Thread fetch = binaries.prefetch();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var start = pool.submit(() -> binaries.get("amd64"));
            release.countDown();
            assertThat(start.get(30, TimeUnit.SECONDS)).isEqualTo(AMD64);
        }
        fetch.join();

        assertThat(requests).containsOnlyOnce(AMD64_PATH);
    }

    @Test
    void aFailedStartupFetchDoesNotThrow_andTriesTheOtherArchitecture() throws InterruptedException {
        assets.remove(AMD64_PATH);

        binaries("1.2.3").prefetch().join();

        assertThat(cached("arm64")).hasBinaryContent(ARM64);
    }

    @Test
    void nothingIsFetchedWhenAcornIsOffOrADirectoryIsSet() throws InterruptedException {
        properties.setEnabled(false);
        binaries("1.2.3").prefetch().join();
        properties.setEnabled(true);
        properties.setBinaryDir(tmp.toString());
        binaries("1.2.3").prefetch().join();

        assertThat(requests).isEmpty();
    }

    @Test
    void theBuildPackagesTheHashesAndVersion_butNoBinary() {
        AcornBinaries.Release packaged = AcornBinaries.Release.fromClasspath();

        assertThat(packaged.version()).isNotBlank();
        assertThat(packaged.sha256()).containsOnlyKeys("amd64", "arm64");
        assertThat(packaged.sha256().values()).allMatch(h -> h.matches("[0-9a-f]{64}"));
        assertThat(getClass().getResource("/acorn/orchard-acorn-linux-amd64")).isNull();
        assertThat(getClass().getResource("/acorn/orchard-acorn-linux-arm64")).isNull();
    }
}
