package dev.orchard.core.model;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PlotJsonTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder()
        .changeDefaultVisibility(vc -> vc.withFieldVisibility(JsonAutoDetect.Visibility.ANY))
        .build();

    private static final UUID ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID GROVE_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID PROVIDER_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final Instant PLANTED = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant READY = Instant.parse("2026-12-01T10:01:00Z");

    private static PodPlot podPlot() {
        return new PodPlot(ID, GROVE_ID, PROVIDER_ID, "h-1", PlotState.DORMANT, PLANTED, READY,
            Path.of("/var/lib/orchard/workspaces/" + ID), new ContainerSpec(2, 2048),
            "vscode", "orchard", "grove-1", 20);
    }

    @Test
    void storedContainerRowStillLoads() {
        String stored = """
            {"@type":"container","id":"11111111-1111-1111-1111-111111111111",\
            "groveId":"22222222-2222-2222-2222-222222222222",\
            "providerId":"33333333-3333-3333-3333-333333333333","providerHandle":"h-1","state":"ROOTED",\
            "plantedAt":"2026-12-01T10:00:00Z","readyAt":"2026-12-01T10:01:00Z",\
            "workspacePath":"file:///srv/plots/a/a","runtime":"PODMAN",\
            "spec":{"cpuCores":2,"memoryMb":2048},"remoteUser":"vscode"}""";

        assertThat(MAPPER.readValue(stored, Plot.class)).isEqualTo(new EngineContainerPlot(ID, GROVE_ID,
            PROVIDER_ID, "h-1", PlotState.ROOTED, PLANTED, READY, Path.of("/srv/plots/a/a"),
            ContainerRuntime.PODMAN, new ContainerSpec(2, 2048), "vscode"));
    }

    @Test
    void storedPodRowWithARuntimeStillLoads() {
        String stored = """
            {"@type":"pod","id":"11111111-1111-1111-1111-111111111111",\
            "groveId":"22222222-2222-2222-2222-222222222222",\
            "providerId":"33333333-3333-3333-3333-333333333333","providerHandle":"h-1","state":"DORMANT",\
            "plantedAt":"2026-12-01T10:00:00Z","readyAt":"2026-12-01T10:01:00Z",\
            "workspacePath":"file:///var/lib/orchard/workspaces/11111111-1111-1111-1111-111111111111",\
            "runtime":"DOCKER","spec":{"cpuCores":2,"memoryMb":2048},"remoteUser":"vscode",\
            "namespace":"orchard","podName":"grove-1","diskGb":20}""";
        ObjectMapper strict = JsonMapper.builder()
            .changeDefaultVisibility(vc -> vc.withFieldVisibility(JsonAutoDetect.Visibility.ANY))
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

        assertThat(strict.readValue(stored, Plot.class)).isEqualTo(podPlot());
    }

    @Test
    void engineContainerPlotKeepsItsRuntime() {
        EngineContainerPlot plot = new EngineContainerPlot(ID, GROVE_ID, PROVIDER_ID, "h-1", PlotState.ROOTED,
            PLANTED, READY, Path.of("/srv/plots/a/a"), ContainerRuntime.PODMAN, new ContainerSpec(2, 2048), "vscode");

        String json = MAPPER.writeValueAsString(plot);

        assertThat(json).contains("\"@type\":\"container\"", "\"runtime\":\"PODMAN\"");
        assertThat(MAPPER.readValue(json, Plot.class)).isEqualTo(plot);
    }

    @Test
    void podPlotRoundTrips() {
        String json = MAPPER.writeValueAsString(podPlot());

        assertThat(json).contains("\"@type\":\"pod\"").doesNotContain("\"runtime\"");
        assertThat(MAPPER.readValue(json, Plot.class)).isEqualTo(podPlot());
    }

    @Test
    void withStateKeepsPodFields() {
        ContainerPlot rooted = podPlot().withState(PlotState.ROOTED);

        assertThat(rooted).isInstanceOfSatisfying(PodPlot.class, pod -> {
            assertThat(pod.state()).isEqualTo(PlotState.ROOTED);
            assertThat(pod.readyAt()).isAfter(READY);
            assertThat(pod).usingRecursiveComparison().ignoringFields("state", "readyAt").isEqualTo(podPlot());
        });
        assertThat(podPlot().withState(PlotState.WITHERED).readyAt()).isEqualTo(READY);
        assertThat(podPlot().withRemoteUser("node")).isInstanceOfSatisfying(PodPlot.class, pod -> {
            assertThat(pod.remoteUser()).isEqualTo("node");
            assertThat(pod).usingRecursiveComparison().ignoringFields("remoteUser").isEqualTo(podPlot());
        });
    }
}
