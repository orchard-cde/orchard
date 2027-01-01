package org.orchard.nursery;

import org.orchard.core.model.ContainerSpec;
import org.orchard.core.model.PlotState;
import org.orchard.core.model.PodPlot;
import org.orchard.vine.CommandRunner;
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
    void missingCliErrorCarriesTheProvidersRemedy() throws Exception {
        PodPlot plot = new PodPlot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "grove-1",
            PlotState.ROOTED, Instant.now(), Instant.now(), Path.of("/workspaces/p"),
            new ContainerSpec(2, 2048), null, "groves", "grove-1", 20);
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute("devcontainer --version")).thenThrow(new IOException("not found"));

        assertThatThrownBy(() -> GroveProvider.verifyDevcontainerCli(plot, "0.93.0", runner, "do this"))
            .isInstanceOf(SeedlingProvisioningException.class)
            .hasMessage("Plot " + plot.id() + " missing devcontainer CLI — do this");
    }
}
