package org.orchard.api.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The acorn binaries, which trellis does not carry. Each is the release asset of trellis's own
 * version, checked against the SHA-256 the build recorded in trellis and cached under
 * {@code ~/.orchard/acorn/<version>/}; the cache is checked again on every first read.
 * {@code orchard.acorn.binary-dir} replaces both, unchecked.
 */
@Component
public final class AcornBinaries {

    private static final Logger log = LoggerFactory.getLogger(AcornBinaries.class);
    private static final List<String> ARCHITECTURES = List.of("amd64", "arm64");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(2);

    /** What the build recorded: trellis's version and the hash of each architecture's binary. */
    record Release(String version, Map<String, String> sha256) {

        static Release fromClasspath() {
            Properties recorded = new Properties();
            try (InputStream in = AcornBinaries.class.getResourceAsStream("/acorn/acorn.properties")) {
                if (in == null) {
                    return new Release("", Map.of());
                }
                recorded.load(in);
            } catch (IOException e) {
                throw new IllegalStateException("could not read /acorn/acorn.properties", e);
            }
            return new Release(recorded.getProperty("version", ""), Map.of(
                "amd64", recorded.getProperty("linux-amd64", ""),
                "arm64", recorded.getProperty("linux-arm64", "")));
        }
    }

    private final AcornProperties properties;
    private final Release release;
    private final Path cacheDir;
    // Verified bytes, so an unwritable cache does not mean a download per grove start.
    private final Map<String, byte[]> verified = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    @Autowired
    public AcornBinaries(AcornProperties properties) {
        this(properties, Release.fromClasspath(), Path.of(System.getProperty("user.home"), ".orchard", "acorn"));
    }

    AcornBinaries(AcornProperties properties, Release release, Path cacheDir) {
        this.properties = properties;
        this.release = release;
        this.cacheDir = cacheDir;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void fetchOnStartup() {
        prefetch();
    }

    /** Fetches every architecture on its own thread; a failure is retried when a grove needs it. */
    Thread prefetch() {
        return Thread.ofVirtual().name("acorn-fetch").start(() -> {
            if (!properties.isEnabled() || operatorDir() != null) {
                return;
            }
            for (String arch : ARCHITECTURES) {
                try {
                    get(arch);
                } catch (RuntimeException e) {
                    log.warn("{}. It is tried again when a grove needs it.", e.getMessage());
                }
            }
        });
    }

    /**
     * The binary for a Go architecture.
     *
     * @throws IllegalStateException when it cannot be had; the message says why
     */
    public byte[] get(String arch) {
        String name = "orchard-acorn-linux-" + arch;
        Path operatorDir = operatorDir();
        if (operatorDir != null) {
            Path file = operatorDir.resolve(name);
            try {
                return Files.readAllBytes(file);
            } catch (IOException e) {
                throw new IllegalStateException("cannot read " + file + " (ORCHARD_ACORN_BINARY_DIR): "
                    + e.getClass().getSimpleName(), e);
            }
        }
        ReentrantLock lock = locks.computeIfAbsent(arch, a -> new ReentrantLock());
        lock.lock();
        try {
            byte[] binary = verified.get(arch);
            if (binary == null) {
                binary = load(arch, name);
                verified.put(arch, binary);
            }
            return binary;
        } finally {
            lock.unlock();
        }
    }

    private Path operatorDir() {
        String dir = properties.getBinaryDir();
        return dir == null || dir.isBlank() ? null : Path.of(dir);
    }

    private byte[] load(String arch, String name) {
        String expected = release.sha256().getOrDefault(arch, "");
        if (expected.isBlank()) {
            throw unavailable(name, "this trellis was built without its checksum", null);
        }
        Path cached = cacheDir.resolve(release.version()).resolve(name);
        if (Files.isRegularFile(cached)) {
            try {
                byte[] binary = Files.readAllBytes(cached);
                if (sha256(binary).equals(expected)) {
                    return binary;
                }
                log.warn("Ignoring {}: its checksum does not match this trellis", cached);
            } catch (IOException e) {
                log.warn("Could not read {}: {}", cached, e.toString());
            }
        }
        byte[] binary = download(name, expected);
        cache(cached, binary);
        return binary;
    }

    private byte[] download(String name, String expected) {
        String base = properties.getDownloadBaseUrl().replaceAll("/+$", "");
        if (release.version().endsWith("-SNAPSHOT") && base.equals(AcornProperties.DEFAULT_DOWNLOAD_BASE_URL)) {
            throw unavailable(name, "version " + release.version() + " is a source build, which has no release", null);
        }
        String url = base + "/v" + release.version() + "/" + name;
        byte[] body;
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()) {
            var pending = client.sendAsync(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
            try {
                // A request timeout would not bound a body that stops halfway.
                HttpResponse<byte[]> response = pending.get(DOWNLOAD_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                if (response.statusCode() != 200) {
                    throw unavailable(name, "GET " + url + " returned HTTP " + response.statusCode(), null);
                }
                body = response.body();
            } catch (ExecutionException e) {
                throw unavailable(name, "GET " + url + " failed: " + e.getCause(), e);
            } catch (TimeoutException e) {
                client.shutdownNow();
                throw unavailable(name, "GET " + url + " timed out", e);
            } catch (InterruptedException e) {
                client.shutdownNow();
                Thread.currentThread().interrupt();
                throw unavailable(name, "the download was interrupted", e);
            }
        }
        String actual = sha256(body);
        if (!actual.equals(expected)) {
            throw unavailable(name, "checksum mismatch for " + url + " (expected " + expected + ", got " + actual + ")", null);
        }
        log.info("Downloaded {} from {}", name, url);
        return body;
    }

    private static IllegalStateException unavailable(String name, String reason, Throwable cause) {
        return new IllegalStateException("acorn binary " + name + " is unavailable: " + reason
            + ". Set ORCHARD_ACORN_BINARY_DIR to a directory that holds it", cause);
    }

    private static void cache(Path cached, byte[] binary) {
        try {
            Files.createDirectories(cached.getParent());
            Path temp = Files.createTempFile(cached.getParent(), ".download-", null);
            try {
                Files.write(temp, binary);
                Files.move(temp, cached, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            log.warn("Could not cache {}: {}", cached, e.toString());
        }
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
