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

        /** Null when the exec target is the grove itself. */
        ContainerRuntime runtime();

        String containerId();

        /** Null on a container runs as the image's user; always null for a pod, whose entry script picks it. */
        String user();

        /**
         * Null on a container starts in the image's working directory; always null for a pod, whose entry
         * script picks it.
         */
        String workspaceFolder();
    }

    /** A container on a docker or podman engine; a null {@code engineUrl} is the gateway's own engine. */
    record Container(ContainerRuntime runtime, String containerId, String user, String workspaceFolder,
                     String engineUrl) implements ExecTarget {}

    /** A Kubernetes pod that is the fruit; its entry script picks the user and working directory. */
    record Pod(String namespace, String podName) implements ExecTarget {

        @Override
        public ContainerRuntime runtime() {
            return null;
        }

        @Override
        public String containerId() {
            return podName;
        }

        @Override
        public String user() {
            return null;
        }

        @Override
        public String workspaceFolder() {
            return null;
        }
    }
}
