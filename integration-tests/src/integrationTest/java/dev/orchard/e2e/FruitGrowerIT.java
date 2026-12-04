package dev.orchard.e2e;

import dev.orchard.core.model.DevfileSeed;
import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.FruitState;
import dev.orchard.core.model.LifecycleCommand;
import dev.orchard.core.model.Seed;
import dev.orchard.core.model.Plot;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.VmPlot;
import dev.orchard.core.model.VmSpec;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.api.service.ProviderInstanceService;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ExecTarget;
import dev.orchard.trellis.OrchardApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end proof for issue #74: features actually apply via the new
 * {@code @devcontainers/cli} grow path, and {@link Fruit#containerName()} survives
 * the CLI transition (regression-critical — it's the join key to docker/SSH and a
 * sentinel value would mean the rest of the system can't observe the running
 * container).
 *
 * <p>This test deliberately mirrors {@link GroveLifecycleE2ETest}'s shape — Spring
 * Boot context against the {@code e2etest} profile, {@link QemuPrerequisiteExtension}
 * gates execution to environments that actually have QEMU / cloud-init / SSH keys.
 * Unlike that test, we bypass the HTTP API and drive the {@link GroveProvider}
 * and {@link FruitGrower} beans directly so the assertions land squarely on the
 * regression-critical surfaces (CLI invocation, containerName preservation,
 * feature application).
 */
@SpringBootTest(
    classes = OrchardApplication.class,
    properties = {
        "orchard.nursery.use-devcontainer-cli=true"
    }
)
@ActiveProfiles({"devserver", "e2etest"})
@ExtendWith(QemuPrerequisiteExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FruitGrowerIT {

    private static final String FEATURE_ID = "ghcr.io/devcontainers/features/common-utils:2";
    private static final String FEATURE_USERNAME = "orchard";

    @Autowired
    private ProviderInstanceRegistry providerRegistry;

    @Autowired
    private ProviderInstanceService providerInstances;

    @Autowired
    private FruitGrower fruitGrower;

    @Autowired
    private DevcontainerCliConfig devcontainerCliConfig;

    private GroveProvider provider;
    private VmPlot plot;

    @BeforeAll
    void plantSeedling() {
        var current = providerInstances.list().stream()
            .filter(instance -> "qemu-local".equals(instance.name()))
            .findFirst().orElseThrow();
        providerInstances.update(current.id(), current.name(), "qemu-local",
            QemuInstanceConfig.e2e(current.config()));
        provider = providerRegistry.provider(providerRegistry.defaultInstance().orElseThrow().id());
        assertThat(provider.name())
            .as("Default provider must be qemu-local for this IT")
            .isEqualTo("qemu-local");

        Plot reserved = provider.reserve(UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        Plot planted = provider.plantSubstrate(reserved).join();
        assertThat(planted).isInstanceOf(VmPlot.class);
        plot = (VmPlot) planted;
        assertThat(plot.state())
            .as("Plot must reach ROOTED — plantSubstrate() returned %s", plot.state())
            .isEqualTo(PlotState.ROOTED);
        assertThat(plot.host()).isNotBlank();
        assertThat(plot.sshPort()).isPositive();

        waitForCloudInit();
    }

    /**
     * Resolves the command channel the same way production does — through the provider's
     * {@link dev.orchard.vine.Vine}, not by constructing an SSH client. Deliberately fresh per
     * call: {@code vine()} rebuilds from the plot's current endpoint (#86), and a
     * container-backed provider returns a non-SSH runner here without this test changing.
     */
    private CommandRunner commands() {
        return provider.vine(plot).commands();
    }

    /**
     * The same command channel as {@link #commands()}, packaged the way production code hands it
     * to {@link FruitGrower}: bundled with the workspace path and the seedling's id for
     * correlation.
     */
    private ExecTarget execTarget() {
        return new ExecTarget(commands(), "/workspace", plot.id(), ContainerRuntime.DOCKER);
    }

    private void waitForCloudInit() {
        CommandRunner ssh = commands();
        int maxAttempts = 60;
        for (int i = 0; i < maxAttempts; i++) {
            try {
                String status = ssh.execute("cloud-init status 2>/dev/null || echo 'not available'").trim();
                if (status.contains("done") || status.contains("not available")) {
                    return;
                }
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Test
    void devcontainerCliIsInstalledAtExpectedVersion() throws Exception {
        String version = commands().execute("devcontainer --version").trim();
        assertThat(version)
            .as("cloud-init must install the pinned @devcontainers/cli version")
            .isEqualTo(devcontainerCliConfig.version());
    }

    @Test
    void growsFruitViaCliAppliesFeatureAndCompostsCleanly() throws Exception {
        // Stage devcontainer.json with a real, public feature on the seedling's workspace.
        // The CLI reads /workspace/.devcontainer/devcontainer.json by default.
        CommandRunner ssh = commands();
        ssh.execute("mkdir -p /workspace/.devcontainer");
        String devcontainerJson = """
            {
              "name": "orchard-fruit-it",
              "image": "mcr.microsoft.com/devcontainers/base:ubuntu",
              "features": {
                "%s": { "username": "%s" }
              }
            }
            """.formatted(FEATURE_ID, FEATURE_USERNAME);
        // base64-encode to avoid heredoc / quoting surprises through ssh argv.
        String b64 = java.util.Base64.getEncoder().encodeToString(devcontainerJson.getBytes());
        ssh.execute("echo " + b64 + " | base64 -d > /workspace/.devcontainer/devcontainer.json");

        // Build the Seed/Fruit mirroring how SeedParser would shape them. We only need image +
        // features here — the CLI path reads the on-disk devcontainer.json for everything else.
        Map<String, Map<String, Object>> features = new LinkedHashMap<>();
        features.put(FEATURE_ID, Map.of("username", FEATURE_USERNAME));

        Seed seed = Seed.devcontainer()
            .name("orchard-fruit-it")
            .image("mcr.microsoft.com/devcontainers/base:ubuntu")
            .features(features)
            .build();

        Fruit budding = Fruit.bud(plot.groveId(), plot.id(), seed);
        assertThat(budding.containerName()).isNotBlank();

        Fruit grown = fruitGrower.grow(execTarget(), budding).join();
        try {
            assertGrownWithContainerName(grown);
            assertFeatureApplied(grown);
            assertPicksAndComposts(grown);
        } finally {
            compostQuietly(grown);
        }
    }

    private void assertGrownWithContainerName(Fruit grown) throws Exception {
        assertThat(grown.state())
            .as("grow: Fruit must reach RIPE — grow() returned %s", grown.state())
            .isEqualTo(FruitState.RIPE);

        // Regression-critical: containerName must survive the CLI transition.
        // Pre-#74 the CLI path silently lost this field, breaking every downstream consumer
        // (grove status, SSH config rendering, docker exec join).
        assertThat(grown.containerName())
            .as("grow: Fruit.containerName must be non-null and non-blank after CLI grow")
            .isNotNull()
            .isNotBlank();
        assertThat(grown.containerId())
            .as("grow: Fruit.containerId must be set by the CLI outcome line")
            .isNotBlank();

        String running = commands().execute(
            "docker inspect " + grown.containerName()
                + " --format '{{.State.Running}}'").trim();
        assertThat(running)
            .as("grow: container named %s must be running on the seedling", grown.containerName())
            .isEqualTo("true");
    }

    private void assertFeatureApplied(Fruit grown) throws Exception {
        // common-utils with username=orchard creates a real local user inside the container.
        // `id orchard` proves the feature actually ran — the legacy docker path would silently
        // skip features and this assertion would fail with "no such user".
        String idOutput = commands()
            .execute("docker exec " + grown.containerId() + " id " + FEATURE_USERNAME)
            .trim();

        assertThat(idOutput)
            .as("feature: common-utils must have created the '%s' user inside the container",
                FEATURE_USERNAME)
            .contains("uid=")
            .contains(FEATURE_USERNAME);
    }

    private void assertPicksAndComposts(Fruit grown) {
        Fruit picked = fruitGrower.pick(execTarget(), grown).join();
        assertThat(picked.state()).as("pick: state").isEqualTo(FruitState.PICKED);

        fruitGrower.compost(execTarget(), grown).join();

        // After compost, docker inspect should fail (non-zero exit) because the container is gone.
        // CommandRunner.execute() raises IOException on non-zero exit — that's the success signal here.
        boolean inspectFailed;
        try {
            commands().execute("docker inspect " + grown.containerId() + " > /dev/null 2>&1");
            inspectFailed = false;
        } catch (Exception expected) {
            inspectFailed = true;
        }
        assertThat(inspectFailed)
            .as("compost: docker inspect must fail after compost — container should be removed")
            .isTrue();
    }

    private void compostQuietly(Fruit fruit) {
        if (fruit.containerId() == null) {
            return;
        }
        try {
            fruitGrower.compost(execTarget(), fruit).join();
        } catch (Exception ignored) {
            // Best effort; @AfterAll uproots the whole seedling
        }
    }

    @Test
    void growsFruitViaDevfileDockerAndRunsPreStartPostStartCommands() throws Exception {
        Seed seed = DevfileSeed.builder()
                .name("devfile-lifecycle-test")
                .image("alpine:3.19")
                .preStartCommand(new LifecycleCommand.Sequential(
                    List.of("echo pre-start-ran > /tmp/prestart-marker")))
                .postStartCommand(new LifecycleCommand.Sequential(
                    List.of("echo post-start-ran > /tmp/poststart-marker")))
                .build();

        Fruit budding = Fruit.bud(plot.groveId(), plot.id(), seed);

        CommandRunner ssh = commands();
        Fruit devfileGrown = fruitGrower.grow(execTarget(), budding).join();

        try {
            assertThat(devfileGrown.state()).isEqualTo(FruitState.RIPE);
            assertThat(devfileGrown.containerId()).isNotBlank();

            // preStartCommand ran on the seedling host before the container started.
            String preStartMarker = ssh.execute("cat /tmp/prestart-marker").trim();
            assertThat(preStartMarker).isEqualTo("pre-start-ran");

            // postStartCommand ran inside the container after it started.
            String postStartMarker = ssh
                .execute("docker exec " + devfileGrown.containerId() + " cat /tmp/poststart-marker")
                .trim();
            assertThat(postStartMarker).isEqualTo("post-start-ran");
        } finally {
            fruitGrower.compost(execTarget(), devfileGrown).join();
            ssh.execute("rm -f /tmp/prestart-marker");
        }
    }

    @AfterAll
    void uprootSeedling() {
        // Layer 1: uproot the VM via the provider so QEMU process + disk image are cleaned up.
        if (plot != null && provider != null) {
            try {
                provider.uproot(plot).join();
            } catch (Exception ignored) {
                // Fall through to process cleanup.
            }
        }

        // Layer 2: kill any orphaned QEMU processes spawned by this test. Matches
        // GroveLifecycleE2ETest's belt-and-braces pattern — Conductor-style worktrees can leak
        // QEMU processes across test runs if uproot() didn't get a chance to land.
        try {
            new ProcessBuilder("pkill", "-f", "qemu-system.*orchard-e2e")
                .redirectErrorStream(true)
                .start()
                .waitFor();
        } catch (Exception ignored) {
            // Best effort.
        }
    }
}
