package dev.orchard.api.dto;

import dev.orchard.core.model.ContainerRuntime;

import java.util.UUID;

/**
 * Route info the SSH gateway needs to reach a grove. {@code kind} is {@code "vm"} (host and
 * sshPort set) or {@code "container"} (runtime, containerId, user and workspaceFolder set; user
 * and workspaceFolder may be null). {@code engineUrl} is the configured container engine endpoint for
 * local container routes, null when unset. {@code namespace} and {@code podName} are set only for a container grove that runs in a pod.
 */
public record GatewayGroveResponse(
    UUID groveId,
    UUID cultivatorId,
    String state,
    String kind,
    String host,
    Integer sshPort,
    ContainerRuntime runtime,
    String containerId,
    String user,
    String workspaceFolder,
    String engineUrl,
    String namespace,
    String podName
) {}
