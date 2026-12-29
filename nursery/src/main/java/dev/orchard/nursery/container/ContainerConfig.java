package dev.orchard.nursery.container;

import dev.orchard.core.model.PlotResources;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.nursery.MachineTypes;
import dev.orchard.nursery.ProviderConfiguration;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Configuration for the container provider: the host directory under which each plot's workspace
 * lives (default {@code ${user.home}/.orchard/plots}), and the engine endpoint ({@code unix://} or
 * {@code tcp://}), null to use the environment's engine, and the memory per CPU count.
 *
 * <p>{@code gatewayUrl} is the WebSocket URL acorn dials inside the grove to reach this host's
 * gateway. Blank means {@link #DEFAULT_GATEWAY_URL}: the local engine's host alias, which the
 * provider injects into every fruit container at creation time.
 */
public record ContainerConfig(Path workspaceRoot, String engineUrl,
                              Map<Integer, ContainerConfig.MachineShape> machineTypeMapping,
                              String gatewayUrl)
    implements ProviderConfiguration<ContainerGroveProvider>, MachineTypes<ContainerConfig.MachineShape> {

    /** Host alias injected into engine containers, on the gateway's acorn listener port. */
    public static final String DEFAULT_GATEWAY_URL = "wss://host.docker.internal:8443/acorn/v1/connect";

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
        if (gatewayUrl == null || gatewayUrl.isBlank()) {
            gatewayUrl = DEFAULT_GATEWAY_URL;
        }
    }

    public static ContainerConfig defaults() {
        return new ContainerConfig(null, null, null, null);
    }

    @Override
    public MachineShape defaultMachineType() {
        return DEFAULT_MACHINE_TYPES.get(PlotSizes.DEFAULT.small().cpuCores());
    }

    @Override
    public Map<String, Object> relocatingFields() {
        Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("engineUrl", engineUrl);
        fields.put("gatewayUrl", gatewayUrl);
        return Collections.unmodifiableMap(fields);
    }
}
