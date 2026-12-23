package dev.orchard.api.dto;

import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PlotInfoTest {

    @Test
    void podPlotReportsContainerKind() {
        PodPlot pod = new PodPlot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "h-1",
            PlotState.ROOTED, Instant.now(), Instant.now(), Path.of("/var/lib/orchard/workspaces/p"),
            ContainerRuntime.DOCKER, new ContainerSpec(2, 2048), null, "orchard", "grove-1", 20);

        PlotInfo info = PlotInfo.from(pod, id -> Optional.of("kube"));

        assertThat(info.kind()).isEqualTo(PlotKind.CONTAINER);
        assertThat(info.runtime()).isEqualTo(ContainerRuntime.DOCKER);
    }
}
