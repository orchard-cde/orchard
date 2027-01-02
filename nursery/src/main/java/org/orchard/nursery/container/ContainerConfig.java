package org.orchard.nursery.container;

import org.orchard.core.model.PlotResources;
import org.orchard.core.model.PlotSizes;
import org.orchard.nursery.MachineTypes;
import org.orchard.nursery.ProviderConfiguration;

import java.net.URI;
import java.net.URISyntaxException;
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
 * gateway. It must be a {@code wss://} URL; blank means {@link #DEFAULT_GATEWAY_URL}, the local
 * engine's host alias (see {@code DevcontainerCli} for when it is added to a container). It is
 * rewritten into the grove on every start, so it can be changed while groves exist.
 */
public record ContainerConfig(Path workspaceRoot, String engineUrl,
                              Map<Integer, ContainerConfig.MachineShape> machineTypeMapping,
                              String gatewayUrl)
    implements ProviderConfiguration<ContainerGroveProvider>, MachineTypes<ContainerConfig.MachineShape> {

    /** The engine's host alias, on the gateway's acorn listener port. */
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
        // acorn dials nothing but wss, and would exit at start on anything else.
        if (!isWssUrl(gatewayUrl)) {
            throw new IllegalArgumentException("gatewayUrl must be a wss:// URL with a host: " + gatewayUrl);
        }
    }

    private static boolean isWssUrl(String url) {
        try {
            URI uri = new URI(url);
            return "wss".equalsIgnoreCase(uri.getScheme()) && uri.getRawAuthority() != null;
        } catch (URISyntaxException e) {
            return false;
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
        return Collections.unmodifiableMap(fields);
    }
}
