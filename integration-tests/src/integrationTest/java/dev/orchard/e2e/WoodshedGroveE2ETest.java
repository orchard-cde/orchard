package dev.orchard.e2e;

import dev.orchard.api.dto.GroveResponse;
import dev.orchard.api.dto.ProviderInstanceResponse;
import dev.orchard.trellis.OrchardApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static dev.orchard.e2e.GroveClient.runOnSeedling;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * QEMU groves with the default seed and a real Woodshed on the host, which the guest reaches at
 * {@code 10.0.2.2}. The guest is the only container engine that talks to it.
 */
// The property is read by nothing. It keeps this class out of the context cache it would otherwise share, where
// groves that earlier classes left behind stop the provider from being moved to this class's VM storage.
@SpringBootTest(classes = OrchardApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "orchard.e2e.context=woodshed")
@ActiveProfiles({"devserver", "e2etest"})
@ExtendWith(QemuPrerequisiteExtension.class)
class WoodshedGroveE2ETest {

    private static final String HOSTS_TOML = """
        /etc/docker/certs.d/docker.io/hosts.toml
        /etc/docker/certs.d/ghcr.io/hosts.toml
        /etc/docker/certs.d/mcr.microsoft.com/hosts.toml""";
    private static final long LAYERS = 100_000_000;
    // Its own range, so a suite running on {@link E2ETestConstants}'s cannot take a port from under it.
    private static final int SSH_PORT_RANGE_START = 49300;
    private static final int SSH_PORT_RANGE_END = 49399;

    // Its own directory: /tmp/orchard-e2e is shared with any other suite running on this machine.
    private static Path vmStorage;

    @LocalServerPort
    private int port;

    @TempDir
    Path directory;

    private GroveClient groves;
    private ProviderInstanceResponse original;

    @BeforeAll
    static void createVmStorage() throws IOException {
        vmStorage = Files.createTempDirectory("woodshed-e2e-vms-");
    }

    @BeforeEach
    void connect() {
        groves = new GroveClient("http://localhost:" + port);
        original = groves.provider("qemu-local");
    }

    @AfterEach
    void restoreProvider() {
        groves.updateProvider(original, original.config());
    }

    @AfterAll
    static void killOwnStrayVms() throws Exception {
        new ProcessBuilder("pkill", "-f", "qemu-system.*" + vmStorage.getFileName()).start()
            .waitFor(10, TimeUnit.SECONDS);
        FileSystemUtils.deleteRecursively(vmStorage);
    }

    @Test
    @Timeout(value = 45, unit = TimeUnit.MINUTES)
    void grovePullsThroughWoodshedAndTheNextOneIsServedFromItsCache() throws Exception {
        try (var woodshed = WoodshedServer.start(directory)) {
            useWoodshed(guestUrl(woodshed.port()));

            inGrove("cold cache", sshPort -> {
                assertThat(hostsToml(sshPort)).as("cold: hosts.toml after boot").isEqualTo(HOSTS_TOML);
                report("cold", woodshed);
            });
            long coldUpstream = woodshed.bytesServed("upstream");
            long coldCache = woodshed.bytesServed("cache");
            assertThat(coldUpstream).as("cold: image layers came through Woodshed").isGreaterThan(LAYERS);
            assertThat(woodshed.accessLog()).as("cold: the guest's Docker asked for the fixture's image")
                .anyMatch(line -> line.contains("/v2/devcontainers/java/blobs/")
                    && line.contains("ns=mcr.microsoft.com") && line.contains("docker/"));

            inGrove("warm cache", sshPort -> report("warm", woodshed));
            assertThat(woodshed.bytesServed("cache") - coldCache).as("warm: layers came from the cache")
                .isGreaterThan(LAYERS);
            assertThat(woodshed.bytesServed("upstream") - coldUpstream).as("warm: no layer fetched again")
                .isLessThan(1_000_000);
        }
    }

    /** The control for the test above: the same Woodshed is up, and only {@code woodshedUrl} is missing. */
    @Test
    @Timeout(value = 25, unit = TimeUnit.MINUTES)
    void withoutWoodshedUrlTheGuestNeverAsksWoodshed() throws Exception {
        try (var woodshed = WoodshedServer.start(directory)) {
            useWoodshed(null);

            inGrove("no woodshedUrl", sshPort -> {
                assertThat(hostsToml(sshPort)).as("control: hosts.toml").isEmpty();
                report("control", woodshed);
            });

            assertThat(woodshed.bytesServed()).as("control: bytes served").isZero();
            assertThat(woodshed.accessLog()).as("control: requests").isEmpty();
        }
    }

    @Test
    @Timeout(value = 25, unit = TimeUnit.MINUTES)
    void groveFlourishesWhenWoodshedIsStopped() throws Exception {
        String url;
        try (var woodshed = WoodshedServer.start(directory)) {
            url = guestUrl(woodshed.port());
        }
        useWoodshed(url);

        inGrove("woodshed stopped", this::assertMirrorDropped);
    }

    @Test
    @Timeout(value = 25, unit = TimeUnit.MINUTES)
    void groveFlourishesWhenWoodshedNeverAnswers() throws Exception {
        try (var hung = new HungServer()) {
            useWoodshed(guestUrl(hung.port()));

            inGrove("woodshed hung", this::assertMirrorDropped);

            assertThat(hung.connections).as("hung: the guest did reach the stub").isNotEmpty();
        }
    }

    /**
     * The absent hosts.toml is the control, not FLOURISHING: a grove with a stopped Woodshed flourishes
     * without the boot check too, because Docker falls back on a refused connection. daemon.json shows
     * that the Woodshed cloud-init ran, so the file was written before it was removed.
     */
    private void assertMirrorDropped(int sshPort) throws Exception {
        assertThat(runOnSeedling(sshPort, "cat /etc/docker/daemon.json")).contains("containerd-snapshotter");
        assertThat(hostsToml(sshPort)).as("hosts.toml after the boot check").isEmpty();
    }

    private void useWoodshed(String url) {
        Map<String, Object> config = QemuInstanceConfig.e2e(original.config());
        config.put("vmStoragePath", vmStorage.toString());
        config.put("sshPortRangeStart", String.valueOf(SSH_PORT_RANGE_START));
        config.put("sshPortRangeEnd", String.valueOf(SSH_PORT_RANGE_END));
        config.put("woodshedUrl", url);
        groves.updateProvider(original, config);
    }

    private interface GuestCheck {
        void run(int sshPort) throws Exception;
    }

    private void inGrove(String label, GuestCheck check) throws Exception {
        long start = System.nanoTime();
        UUID groveId = groves.plant();
        Throwable failure = null;
        try {
            GroveResponse grove = groves.awaitRooted(groveId, label);
            log("%s: FLOURISHING after %d s", label, Duration.ofNanos(System.nanoTime() - start).toSeconds());
            assertThat(grove.fruits()).as("%s: fruits", label).isNotEmpty();
            assertThat(grove.fruits().getFirst().state()).as("%s: fruit state", label).isEqualTo("RIPE");
            int sshPort = grove.plot().sshPort();
            assertThat(sshPort).as("%s: ssh port", label).isBetween(SSH_PORT_RANGE_START, SSH_PORT_RANGE_END);
            log("%s: guest: %s", label, runOnSeedling(sshPort, "cloud-init status --long 2>&1; "
                + "find /etc/docker/certs.d -name hosts.toml 2>/dev/null; "
                + "echo \"mirror fallbacks in dockerd journal: "
                + "$(sudo journalctl -u docker | grep -c 'trying next host')\"; true"));
            log("%s: ssh port %d", label, sshPort);
            check.run(sshPort);
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            clear(groveId, failure);
        }
    }

    /** A teardown failure must not replace the failure that led to it. */
    private void clear(UUID groveId, Throwable failure) {
        try {
            groves.clearAndAwaitCleared(groveId);
        } catch (RuntimeException | Error e) {
            if (failure == null) {
                throw e;
            }
            failure.addSuppressed(e);
        }
    }

    private static String hostsToml(int sshPort) throws Exception {
        return runOnSeedling(sshPort, "find /etc/docker/certs.d -name hosts.toml 2>/dev/null | sort; true");
    }

    private static String guestUrl(int hostPort) {
        return "http://10.0.2.2:" + hostPort;
    }

    private static void report(String label, WoodshedServer woodshed) {
        List<String> requests = woodshed.accessLog();
        log("%s: woodshed.bytes.served upstream=%d cache=%d, %d requests", label,
            woodshed.bytesServed("upstream"), woodshed.bytesServed("cache"), requests.size());
        requests.forEach(line -> log("%s: access %s", label, line));
    }

    /** Stderr, because the {@code integrationTest} task's logging shows it. */
    private static void log(String format, Object... args) {
        System.err.println("[woodshed-e2e] " + format.formatted(args));
    }

    /** Accepts connections, and never reads or writes. */
    private static final class HungServer implements AutoCloseable {

        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final List<Socket> connections = new CopyOnWriteArrayList<>();

        HungServer() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        connections.add(server.accept());
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() {
            try {
                server.close();
                for (Socket connection : connections) {
                    connection.close();
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
