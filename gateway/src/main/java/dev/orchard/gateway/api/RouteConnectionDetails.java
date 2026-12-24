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

    /** A fruit reached through an exec: {@code <runtime> exec} into a container, or into a grove pod. */
    sealed interface ExecTarget extends RouteConnectionDetails {

        /** Null when the exec target is the grove itself: a pod, which has no engine. */
        ContainerRuntime runtime();

        /** The container's id, or a pod's {@code namespace/name}. */
        String containerId();

        /** Null runs as the image's user, or in a pod as its entry script's default. */
        String user();

        /** Null starts in the image's working directory, or in a pod in its entry script's default. */
        String workspaceFolder();
    }

    /** A container on a docker or podman engine; a null {@code engineUrl} is the gateway's own engine. */
    record Container(ContainerRuntime runtime, String containerId, String user, String workspaceFolder,
                     String engineUrl) implements ExecTarget {}

    /** A Kubernetes pod that is the fruit. */
    record Pod(String namespace, String podName, String user, String workspaceFolder) implements ExecTarget {

        @Override
        public ContainerRuntime runtime() {
            return null;
        }

        @Override
        public String containerId() {
            return namespace + "/" + podName;
        }
    }
}
