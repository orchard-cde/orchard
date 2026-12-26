package dev.orchard.e2e;

import dev.orchard.api.dto.GroveResponse;
import dev.orchard.api.dto.ProviderInstanceResponse;
import dev.orchard.trellis.OrchardApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.orchard.e2e.GroveClient.runOnSeedling;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A QEMU grove whose provider instance sets no Woodshed value, on a server that does. The URL has to be
 * known when the application context starts, so Woodshed gets a port chosen beforehand. The control,
 * the same instance on a server without the setting, is in {@link WoodshedGroveE2ETest}.
 */
@SpringBootTest(classes = OrchardApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"devserver", "e2etest"})
@ExtendWith(QemuPrerequisiteExtension.class)
class WoodshedDeploymentSettingE2ETest {

    private static final int WOODSHED_PORT = freePort();
    // Not the built-in list, so the guest's files show which one it was given.
    private static final String REGISTRIES = "docker.io,mcr.microsoft.com";
    private static final long LAYERS = 100_000_000;
    private static final int SSH_PORT_RANGE_START = 49400;
    private static final int SSH_PORT_RANGE_END = 49499;

    private static Path vmStorage;

    @LocalServerPort
    private int port;

    @TempDir
    Path directory;

    @DynamicPropertySource
    static void deploymentWoodshed(DynamicPropertyRegistry registry) {
        registry.add("orchard.woodshed.url", () -> "http://10.0.2.2:" + WOODSHED_PORT);
        registry.add("orchard.woodshed.registries", () -> REGISTRIES);
    }

    @BeforeAll
    static void createVmStorage() throws IOException {
        vmStorage = Files.createTempDirectory("woodshed-deployment-e2e-vms-");
    }

    @AfterAll
    static void killOwnStrayVms() throws Exception {
        new ProcessBuilder("pkill", "-f", "qemu-system.*" + vmStorage.getFileName()).start()
            .waitFor(10, TimeUnit.SECONDS);
        FileSystemUtils.deleteRecursively(vmStorage);
    }

    @Test
    @Timeout(value = 25, unit = TimeUnit.MINUTES)
    void anInstanceWithoutWoodshedValuesPullsThroughTheDeploymentsWoodshed() throws Exception {
        var groves = new GroveClient("http://localhost:" + port);
        ProviderInstanceResponse original = groves.provider("qemu-local");
        try (var woodshed = WoodshedServer.start(directory, WOODSHED_PORT)) {
            Map<String, Object> config = QemuInstanceConfig.e2e(original.config());
            config.put("vmStoragePath", vmStorage.toString());
            config.put("sshPortRangeStart", String.valueOf(SSH_PORT_RANGE_START));
            config.put("sshPortRangeEnd", String.valueOf(SSH_PORT_RANGE_END));
            groves.updateProvider(original, config);

            UUID groveId = groves.plant();
            try {
                GroveResponse grove = groves.awaitRooted(groveId, "deployment woodshed");
                assertThat(grove.fruits().getFirst().state()).isEqualTo("RIPE");
                assertThat(runOnSeedling(grove.plot().sshPort(),
                    "find /etc/docker/certs.d -name hosts.toml 2>/dev/null | sort; true"))
                    .isEqualTo("""
                        /etc/docker/certs.d/docker.io/hosts.toml
                        /etc/docker/certs.d/mcr.microsoft.com/hosts.toml""");
                System.err.printf("[woodshed-e2e] deployment setting: upstream=%d cache=%d%n",
                    woodshed.bytesServed("upstream"), woodshed.bytesServed("cache"));
                assertThat(woodshed.bytesServed("upstream")).as("image layers came through Woodshed")
                    .isGreaterThan(LAYERS);
                assertThat(groves.provider("qemu-local").config()).as("the fallback is not stored")
                    .containsEntry("woodshedUrl", null)
                    .containsEntry("woodshedRegistries", null);
            } finally {
                groves.clearAndAwaitCleared(groveId);
            }
        } finally {
            groves.updateProvider(original, original.config());
        }
    }

    private static int freePort() {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
