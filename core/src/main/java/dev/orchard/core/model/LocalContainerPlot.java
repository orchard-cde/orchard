package dev.orchard.core.model;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** A container substrate on the local engine: a bind-mounted host workspace. */
public record LocalContainerPlot(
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

    public LocalContainerPlot {
        Objects.requireNonNull(providerId, "providerId");
    }

    @Override
    public LocalContainerPlot withState(PlotState newState) {
        return new LocalContainerPlot(id, groveId, providerId, providerHandle, newState, plantedAt,
            newState == PlotState.ROOTED ? Instant.now() : readyAt,
            workspacePath, runtime, spec, remoteUser);
    }

    @Override
    public LocalContainerPlot withRemoteUser(String newRemoteUser) {
        return new LocalContainerPlot(id, groveId, providerId, providerHandle, state, plantedAt, readyAt,
            workspacePath, runtime, spec, newRemoteUser);
    }
}
