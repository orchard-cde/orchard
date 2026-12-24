package dev.orchard.gateway.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.orchard.core.model.ContainerRuntime;

/**
 * How to reach a grove, one variant per {@link RouteKind}. Each binds from the route's flat JSON object,
 * ignoring the fields it does not declare. A field trellis left out is null; the relay that needs it
 * refuses the channel.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public sealed interface RouteConnectionDetails {

    /** An SSH server in a VM. */
    record Vm(String host, Integer sshPort) implements RouteConnectionDetails {}

    /** A container reached through {@code <runtime> exec}. */
    sealed interface ExecTarget extends RouteConnectionDetails {

        ContainerRuntime runtime();

        String containerId();

        /** Null runs as the image's user. */
        String user();

        /** Null starts in the image's working directory. */
        String workspaceFolder();
    }

    /** A container on a docker or podman engine; a null {@code engineUrl} is the gateway's own engine. */
    record Container(ContainerRuntime runtime, String containerId, String user, String workspaceFolder,
                     String engineUrl) implements ExecTarget {}

    /** A container inside a Kubernetes pod. */
    record Pod(ContainerRuntime runtime, String containerId, String user, String workspaceFolder,
               String namespace, String podName) implements ExecTarget {}
}
