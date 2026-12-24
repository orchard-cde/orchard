package dev.orchard.api.dto;

import dev.orchard.core.model.ContainerRuntime;

import java.util.LinkedHashMap;
import java.util.Map;

/** How the SSH gateway reaches a grove, one variant per wire {@code kind}. */
public sealed interface RouteConnectionDetails {

    String kind();

    /** The variant's fields, as they sit beside {@code kind} in the route's flat JSON object. */
    Map<String, Object> fields();

    /** An SSH server in a VM. */
    record Vm(String host, Integer sshPort) implements RouteConnectionDetails {

        @Override
        public String kind() {
            return "vm";
        }

        @Override
        public Map<String, Object> fields() {
            Map<String, Object> fields = legacyFields();
            fields.put("host", host);
            fields.put("sshPort", sshPort);
            return fields;
        }
    }

    /**
     * A container on a docker or podman engine. {@code user} and {@code workspaceFolder} may be null;
     * {@code engineUrl} is the configured engine endpoint, null when unset.
     */
    record Container(ContainerRuntime runtime, String containerId, String user, String workspaceFolder,
                     String engineUrl) implements RouteConnectionDetails {

        @Override
        public String kind() {
            return "container";
        }

        @Override
        public Map<String, Object> fields() {
            Map<String, Object> fields = legacyFields();
            fields.put("runtime", runtime);
            fields.put("containerId", containerId);
            fields.put("user", user);
            fields.put("workspaceFolder", workspaceFolder);
            fields.put("engineUrl", engineUrl);
            return fields;
        }
    }

    /** A container inside a Kubernetes pod. */
    record Pod(ContainerRuntime runtime, String containerId, String user, String workspaceFolder,
               String namespace, String podName) implements RouteConnectionDetails {

        @Override
        public String kind() {
            return "pod";
        }

        @Override
        public Map<String, Object> fields() {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("runtime", runtime);
            fields.put("containerId", containerId);
            fields.put("user", user);
            fields.put("workspaceFolder", workspaceFolder);
            fields.put("namespace", namespace);
            fields.put("podName", podName);
            return fields;
        }
    }

    /**
     * Every field of a VM or container route, null and in wire order: both kinds send the other's as
     * null, and gateways already deployed were built against those bytes. A new kind needs none of it.
     */
    private static Map<String, Object> legacyFields() {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String name : new String[] {
                "host", "sshPort", "runtime", "containerId", "user", "workspaceFolder", "engineUrl"}) {
            fields.put(name, null);
        }
        return fields;
    }
}
