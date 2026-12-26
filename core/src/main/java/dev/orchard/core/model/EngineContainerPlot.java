package dev.orchard.core.model;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** A container substrate on a docker or podman engine: a bind-mounted host workspace. */
public record EngineContainerPlot(
    UUID id,
    UUID groveId,
    UUID providerId,
    String providerHandle,
    PlotState state,
    Instant plantedAt,
    Instant readyAt,
    Path workspacePath,
    ContainerRuntime runtime,
    ContainerSpec spec,
    String remoteUser
) implements ContainerPlot {

    public EngineContainerPlot {
        Objects.requireNonNull(providerId, "providerId");
    }

    @Override
    public EngineContainerPlot withState(PlotState newState) {
        return new EngineContainerPlot(id, groveId, providerId, providerHandle, newState, plantedAt,
            newState == PlotState.ROOTED ? Instant.now() : readyAt,
            workspacePath, runtime, spec, remoteUser);
    }

    @Override
    public EngineContainerPlot withRemoteUser(String newRemoteUser) {
        return new EngineContainerPlot(id, groveId, providerId, providerHandle, state, plantedAt, readyAt,
            workspacePath, runtime, spec, newRemoteUser);
    }
}
