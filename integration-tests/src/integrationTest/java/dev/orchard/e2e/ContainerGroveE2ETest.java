package dev.orchard.e2e;

import dev.orchard.api.dto.GroveResponse;
import dev.orchard.api.service.GroveService;
import dev.orchard.core.model.ContainerPlot;
import dev.orchard.core.model.PlotState;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.nursery.DevcontainerCli;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.trellis.OrchardApplication;
import dev.orchard.trellis.config.GatewayAddress;
import dev.orchard.vine.ContainerLabels;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.orchard.e2e.E2ETestConstants.E2E_SECRET_NAME;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
    classes = OrchardApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@AutoConfigureTestRestTemplate
@ActiveProfiles({"devserver", "e2etest"})
@ExtendWith({ContainerPrerequisiteExtension.class, OutputCaptureExtension.class})
class ContainerGroveE2ETest {

    private static final Path WORKSPACE_ROOT = newWorkspaceRoot();

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ProviderInstanceRegistry providers;

    @Autowired
    private DevcontainerCli devcontainerCli;

    @Autowired
    private GroveService groveService;

    @Autowired
    private GatewayAddress gatewayAddress;

    @Autowired
    private JdbcTemplate jdbc;

    @LocalServerPort
    private int port;

    private GroveClient groves;
    private UUID containerInstanceId;

    @AfterAll
    static void deleteWorkspaceRoot() throws IOException {
        FileSystemUtils.deleteRecursively(WORKSPACE_ROOT);
    }

    @BeforeEach
    void connect() {
        groves = new GroveClient("http://localhost:" + port);
        containerInstanceId = groves.configureContainer(WORKSPACE_ROOT).id();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void containerGroveFlourishesRunsBeeStopsStartsAndClears(CapturedOutput output) throws Exception {
        String secret = "e2e-" + UUID.randomUUID();
        try {
            groves.putSecret(E2E_SECRET_NAME, secret);
            UUID groveId = groves.plant("container");
            try {
                exerciseContainerGrove(groveId, secret, output);
            } finally {
                groves.clearQuietly(groveId);
            }
        } finally {
            groves.deleteSecretQuietly(E2E_SECRET_NAME);
        }
    }

    private void assertFruitSecretDelivered(UUID groveId, String secret, String step) throws Exception {
        var fruit = GroveClient.PrimaryFruit.of(groveService, providers, groveId);
        GroveClient.assertSecretDelivered(devcontainerCli, fruit, E2E_SECRET_NAME, secret, step);
    }

    private void exerciseContainerGrove(UUID groveId, String secret, CapturedOutput output) throws Exception {
        GroveResponse flourishing;
        try (var probe = SecretLeakProbe.onHost(secret)) {
            flourishing = groves.awaitRooted(groveId, "flourishing");
            assertFruitSecretDelivered(groveId, secret, "flourishing");
        }
        SecretLeakProbe.assertRowsFree(jdbc, secret, "flourishing");
        SecretLeakProbe.assertApiFree(restTemplate, groveId, secret, "flourishing");
        GroveClient.assertGatewaySshConfig(restTemplate, gatewayAddress, groveId);
        assertThat(flourishing.plot().providerId()).as("flourishing: provider").isEqualTo(containerInstanceId);
        assertThat(flourishing.fruits()).as("flourishing: fruits").isNotEmpty();
        ContainerPlot plot = containerPlot(flourishing, PlotState.ROOTED);
        GroveProvider provider = providers.provider(plot.providerId());

        assertThat(provider.vine(plot).commands().execute("cat /etc/os-release"))
            .as("vine: os-release").contains("NAME=");
        assertThat(provider.vine(plot).commands().execute("cd /workspaces/* && git rev-parse HEAD").trim())
            .as("vine: git works in the workspace as the remote user").matches("[0-9a-f]{40}");

        GroveClient.smokeBee(restTemplate, provider, plot, groveId, secret);

        groves.stopAndAwaitDormant(groveId);
        ContainerPlot dormant = containerPlot(groves.get(groveId), PlotState.DORMANT);
        assertThat(provider.inspect(dormant).get().state()).as("stop: inspect").isEqualTo(PlotState.DORMANT);

        GroveResponse resumed;
        try (var probe = SecretLeakProbe.onHost(secret)) {
            groves.start(groveId);
            resumed = groves.awaitRooted(groveId, "start");
            assertFruitSecretDelivered(groveId, secret, "start");
        }
        ContainerPlot resumedPlot = containerPlot(resumed, PlotState.ROOTED);
        assertThat(provider.vine(resumedPlot).commands().execute("cat /etc/os-release"))
            .as("start: vine os-release").contains("NAME=");
        SecretLeakProbe.assertRowsFree(jdbc, secret, "start");
        SecretLeakProbe.assertApiFree(restTemplate, groveId, secret, "start");

        assertThat(groves.get(groveId).missingSecrets()).as("warning: none while stored").isEmpty();
        groves.deleteSecret(E2E_SECRET_NAME);
        assertThat(groves.get(groveId).missingSecrets().getFirst().name()).as("warning: missing after delete")
            .isEqualTo(E2E_SECRET_NAME);
        groves.stopAndAwaitDormant(groveId);
        groves.start(groveId);
        groves.awaitRooted(groveId, "unset");
        var unsetFruit = GroveClient.PrimaryFruit.of(groveService, providers, groveId);
        assertThat(GroveClient.fruitLoginEnv(devcontainerCli, unsetFruit, E2E_SECRET_NAME))
            .as("unset: fruit login shell sees no value").isEmpty();

        groves.clearAndAwaitCleared(groveId);
        assertThat(plot.workspacePath().getParent()).as("clear: plot directory removed").doesNotExist();
        assertThat(containersLabelled(plot)).as("clear: no containers left for plot %s", plot.id()).isEmpty();
        assertThat(output.getAll()).as("trellis log: injection logged, value absent")
            .contains("Injected secrets [" + E2E_SECRET_NAME + "]")
            .doesNotContain(secret);
    }

    /** The persisted plot, so the vine runs as the fruit's remote user exactly as a real grove does. */
    private ContainerPlot containerPlot(GroveResponse grove, PlotState state) {
        ContainerPlot plot = (ContainerPlot) groveService.getGrove(grove.id()).orElseThrow().plot();
        assertThat(plot.state()).as("plot state").isEqualTo(state);
        assertThat(plot.remoteUser()).as("plot remote user").isNotBlank();
        return plot;
    }

    private static String containersLabelled(ContainerPlot plot) throws Exception {
        Process process = new ProcessBuilder(plot.runtime().cli(), "ps", "-aq",
            "--filter", ContainerLabels.filter(plot.id()))
            .redirectErrorStream(true).start();
        String out = new String(process.getInputStream().readAllBytes()).trim();
        assertThat(process.waitFor()).as("%s ps exit code (output: %s)", plot.runtime().cli(), out).isZero();
        return out;
    }

    private static Path newWorkspaceRoot() {
        try {
            return Files.createTempDirectory("orchard-e2e-container-plots");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
