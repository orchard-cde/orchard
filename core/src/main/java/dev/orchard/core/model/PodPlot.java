package dev.orchard.core.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A container substrate that is a Kubernetes pod. It has no container runtime; a stored plot that
 * names one is read without it.
 *
 * @param workspacePath a path inside the pod
 */
@JsonIgnoreProperties("runtime")
public record PodPlot(
    UUID id,
    UUID groveId,
    UUID providerId,
    String providerHandle,
    PlotState state,
    Instant plantedAt,
    Instant readyAt,
    Path workspacePath,
    ContainerSpec spec,
    String remoteUser,
    String namespace,
    String podName,
    int diskGb
) implements ContainerPlot {

    public PodPlot {
        Objects.requireNonNull(providerId, "providerId");
    }

    @Override
    public PodPlot withState(PlotState newState) {
        return new PodPlot(id, groveId, providerId, providerHandle, newState, plantedAt,
            newState == PlotState.ROOTED ? Instant.now() : readyAt,
            workspacePath, spec, remoteUser,
            namespace, podName, diskGb);
    }

    @Override
    public PodPlot withRemoteUser(String newRemoteUser) {
        return new PodPlot(id, groveId, providerId, providerHandle, state, plantedAt, readyAt,
            workspacePath, spec, newRemoteUser,
            namespace, podName, diskGb);
    }
}
