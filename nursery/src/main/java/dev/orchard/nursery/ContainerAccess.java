package dev.orchard.nursery;

import dev.orchard.vine.PodRef;

/** Where a container grove's containers are: on a docker or podman engine, or inside a pod. */
public sealed interface ContainerAccess {

    /** @param engineUrl the engine's configured endpoint; null for the environment's engine */
    record Engine(String engineUrl) implements ContainerAccess {}

    record Pod(PodRef pod) implements ContainerAccess {}
}
