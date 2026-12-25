package dev.orchard.core.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * How the SSH gateway reaches a grove, one variant per {@link Kind}. Trellis sends a variant's fields,
 * after {@code kind}, as part of the route's flat JSON object; the gateway binds each variant from that
 * object, ignoring the fields it does not declare. A field trellis left out is null; the relay that needs
 * it refuses the channel.
 */
@JsonPropertyOrder("kind")
@JsonIgnoreProperties(ignoreUnknown = true)
public sealed interface RouteConnectionDetails {

    /** The wire's {@code kind}, naming the variant the rest of a route binds to. */
    enum Kind {
        @JsonProperty("vm") VM(Vm.class),
        @JsonProperty("container") CONTAINER(Container.class),
        @JsonProperty("pod") POD(Pod.class);

        private final Class<? extends RouteConnectionDetails> type;

        Kind(Class<? extends RouteConnectionDetails> type) {
            this.type = type;
        }

        public Class<? extends RouteConnectionDetails> type() {
            return type;
        }
    }

    @JsonProperty
    Kind kind();

    /** An SSH server in a VM. */
    record Vm(String host, Integer sshPort) implements RouteConnectionDetails {

        @Override
        public Kind kind() {
            return Kind.VM;
        }
    }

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

    /**
     * A container on a docker or podman engine. {@code engineUrl} is the configured engine endpoint; null
     * is the environment's engine.
     */
    record Container(ContainerRuntime runtime, String containerId, String user, String workspaceFolder,
                     String engineUrl) implements ExecTarget {

        @Override
        public Kind kind() {
            return Kind.CONTAINER;
        }
    }

    /** A Kubernetes pod that is the fruit. */
    record Pod(String namespace, String podName, String user, String workspaceFolder) implements ExecTarget {

        @Override
        public Kind kind() {
            return Kind.POD;
        }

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
