package dev.orchard.core.model;

import java.nio.file.Path;

/**
 * A container substrate: a workspace directory and the runtime that owns its fruit, either on a
 * docker or podman engine ({@link EngineContainerPlot}) or inside a Kubernetes pod ({@link PodPlot}).
 */
public sealed interface ContainerPlot extends Plot permits EngineContainerPlot, PodPlot {

    Path workspacePath();

    ContainerRuntime runtime();

    ContainerSpec spec();

    /**
     * The primary fruit's remote user, which commands into the grove run as; null until the fruit
     * has grown, or when the devcontainer names none.
     */
    String remoteUser();

    ContainerPlot withRemoteUser(String remoteUser);

    @Override
    ContainerPlot withState(PlotState state);
}
