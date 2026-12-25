package dev.orchard.harvest;

import dev.orchard.core.model.ContainerPlot;
import dev.orchard.core.model.EngineContainerPlot;
import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.Plot;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.core.model.VmPlot;
import dev.orchard.core.model.VmSpec;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PlotSerializerTest {

    private static final UUID PROVIDER_ID = UUID.fromString("7c1f0e2a-3b4d-4e5f-8a9b-0c1d2e3f4a5b");

    private final PlotSerializer serializer = new PlotSerializer();

    private static VmPlot vmPlot(List<String> keys) {
        return new VmPlot(UUID.randomUUID(), UUID.randomUUID(), PROVIDER_ID, "i-1", PlotState.ROOTED,
            Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:01:00Z"),
            "10.0.0.5", 2222, keys, new VmSpec(4, 8192, 40, "medium", "file"));
    }

    @Test
    void roundTrip_vmPlot() {
        VmPlot plot = vmPlot(List.of());

        assertThat(serializer.deserialize(serializer.serialize(plot))).isEqualTo(plot);
    }

    @Test
    void roundTrip_carriesUuidProviderIdAndProviderHandle() {
        VmPlot plot = vmPlot(List.of());

        String json = serializer.serialize(plot);

        assertThat(json)
            .contains("\"providerHandle\":\"i-1\"")
            .contains("\"providerId\":\"" + PROVIDER_ID + "\"")
            .doesNotContain("providerInstanceId");
        assertThat(serializer.deserialize(json)).isEqualTo(plot);
    }

    @Test
    void roundTrip_germinatingVmPlot_keepsNulls() {
        VmPlot plot = VmPlot.germinate(UUID.randomUUID(), PROVIDER_ID,
            SeedlingSpec.of("small", PlotSizes.DEFAULT.small(), null));

        assertThat(serializer.deserialize(serializer.serialize(plot))).isEqualTo(plot);
    }

    @Test
    void roundTrip_containerPlot() {
        ContainerPlot plot = new EngineContainerPlot(UUID.randomUUID(), UUID.randomUUID(), PROVIDER_ID, "c-1",
            PlotState.ROOTED, Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:01:00Z"),
            Path.of("/srv/groves/g1"), ContainerRuntime.PODMAN, new ContainerSpec(2, 4096), "vscode");

        Plot restored = serializer.deserialize(serializer.serialize(plot));

        assertThat(restored).isEqualTo(plot);
        assertThat(((ContainerPlot) restored).remoteUser()).isEqualTo("vscode");
    }

    @Test
    void serialize_omitsAuthorizedKeys() {
        String json = serializer.serialize(vmPlot(List.of("ssh-ed25519 AAAA test")));

        assertThat(json).doesNotContain("authorizedKeys").doesNotContain("ssh-ed25519");
        assertThat(json).contains("@type").contains("\"vm\"");
    }

    @Test
    void deserialize_unknownType_throws() {
        String json = serializer.serialize(vmPlot(List.of())).replace("\"vm\"", "\"cloud\"");

        assertThatThrownBy(() -> serializer.deserialize(json)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void deserialize_unknownRuntime_throws() {
        ContainerPlot plot = new EngineContainerPlot(UUID.randomUUID(), UUID.randomUUID(), PROVIDER_ID, "c-1",
            PlotState.ROOTED, Instant.now(), null, Path.of("/srv/g"), ContainerRuntime.DOCKER,
            new ContainerSpec(2, 4096), null);
        String json = serializer.serialize(plot).replace("\"DOCKER\"", "\"LXC\"");

        assertThat(json).contains("LXC");
        assertThatThrownBy(() -> serializer.deserialize(json)).isInstanceOf(RuntimeException.class);
    }
}
