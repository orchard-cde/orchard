package dev.orchard.nursery;

import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.vine.CommandRunner;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GroveProviderTest {

    @Test
    void missingCliOnPodNamesHostImage() throws Exception {
        PodPlot plot = new PodPlot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "grove-1",
            PlotState.ROOTED, Instant.now(), Instant.now(), Path.of("/workspaces/p"), ContainerRuntime.DOCKER,
            new ContainerSpec(2, 2048), null, "groves", "grove-1", 20);
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute("devcontainer --version")).thenThrow(new IOException("not found"));

        assertThatThrownBy(() -> GroveProvider.verifyDevcontainerCli(plot, "0.93.0", runner))
            .isInstanceOf(SeedlingProvisioningException.class)
            .hasMessageContaining("check the provider's hostImage")
            .hasMessageNotContaining("npm install");
    }
}
