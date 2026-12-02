package dev.orchard.nursery.container;

import dev.orchard.nursery.MachineTypes;
import dev.orchard.nursery.ProviderConfiguration;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.util.Map;

/**
 * Configuration for the local container provider: the host directory under which each plot's workspace
 * lives (default {@code ${user.home}/.orchard/plots}), and the engine endpoint ({@code unix://} or
 * {@code tcp://}), null to use the environment's engine, and the memory per CPU count.
 */
@ConfigurationProperties("orchard.nursery.container")
public record ContainerConfig(Path workspaceRoot, String engineUrl,
                              Map<Integer, ContainerConfig.MachineShape> machineTypeMapping)
    implements ProviderConfiguration<ContainerGroveProvider>, MachineTypes<ContainerConfig.MachineShape> {

    public record MachineShape(int memoryMb) {
    }

    public ContainerConfig {
        if (workspaceRoot == null) {
            workspaceRoot = Path.of(System.getProperty("user.home"), ".orchard", "plots");
        }
        if (engineUrl != null && engineUrl.isBlank()) {
            engineUrl = null;
        }
        if (machineTypeMapping == null) {
            machineTypeMapping = Map.of(
                2, new MachineShape(4096),
                4, new MachineShape(8192),
                8, new MachineShape(16384));
        }
    }

    @Override
    public MachineShape defaultMachineType() {
        return new MachineShape(4096);
    }
}
