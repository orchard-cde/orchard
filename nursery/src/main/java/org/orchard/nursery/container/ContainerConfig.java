package org.orchard.nursery.container;

import org.orchard.core.model.PlotResources;
import org.orchard.core.model.PlotSizes;
import org.orchard.nursery.MachineTypes;
import org.orchard.nursery.ProviderConfiguration;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Configuration for the container provider: the host directory under which each plot's workspace
 * lives (default {@code ${user.home}/.orchard/plots}), and the engine endpoint ({@code unix://} or
 * {@code tcp://}), null to use the environment's engine, and the memory per CPU count.
 */
public record ContainerConfig(Path workspaceRoot, String engineUrl,
                              Map<Integer, ContainerConfig.MachineShape> machineTypeMapping)
    implements ProviderConfiguration<ContainerGroveProvider>, MachineTypes<ContainerConfig.MachineShape> {

    public record MachineShape(int memoryMb) {
    }

    private static final Map<Integer, MachineShape> DEFAULT_MACHINE_TYPES =
        Stream.of(PlotSizes.DEFAULT.small(), PlotSizes.DEFAULT.medium(), PlotSizes.DEFAULT.large())
            .collect(Collectors.toUnmodifiableMap(PlotResources::cpuCores, r -> new MachineShape(r.memoryMb())));

    public ContainerConfig {
        if (workspaceRoot == null) {
            workspaceRoot = Path.of(System.getProperty("user.home"), ".orchard", "plots");
        }
        if (engineUrl != null && engineUrl.isBlank()) {
            engineUrl = null;
        }
        if (machineTypeMapping == null) {
            machineTypeMapping = DEFAULT_MACHINE_TYPES;
        }
    }

    public static ContainerConfig defaults() {
        return new ContainerConfig(null, null, null);
    }

    @Override
    public MachineShape defaultMachineType() {
        return DEFAULT_MACHINE_TYPES.get(PlotSizes.DEFAULT.small().cpuCores());
    }

    @Override
    public Map<String, Object> relocatingFields() {
        Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("engineUrl", engineUrl);
        return Collections.unmodifiableMap(fields);
    }
}
