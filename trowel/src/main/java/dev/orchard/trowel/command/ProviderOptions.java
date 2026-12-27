package dev.orchard.trowel.command;

import picocli.CommandLine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@CommandLine.Command
abstract class ProviderOptions {

    @CommandLine.Spec(CommandLine.Spec.Target.MIXEE)
    CommandLine.Model.CommandSpec spec;

    abstract void collect(Fields fields);

    String type() {
        return spec.name();
    }

    Map<String, Object> toConfig() {
        Fields fields = new Fields(true, Set.of());
        collect(fields);
        if (!fields.missing.isEmpty()) {
            throw new IllegalArgumentException("missing required option"
                + (fields.missing.size() > 1 ? "s" : "") + ": " + String.join(", ", fields.missing));
        }
        return fields.values;
    }

    Map<String, Object> changes(Set<String> cleared) {
        Fields fields = new Fields(false, cleared);
        collect(fields);
        return fields.values;
    }

    static Map<String, Object> overlay(Map<String, Object> stored, Map<String, Object> changes) {
        Map<String, Object> config = deepCopy(stored);
        config.putAll(changes);
        return config;
    }

    private static Map<String, Object> deepCopy(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) ->
            copy.put((String) key, value instanceof Map<?, ?> nested ? deepCopy(nested) : value));
        return copy;
    }

    static final class Fields {

        private final boolean complete;
        private final Set<String> cleared;
        private final Map<String, Object> values = new LinkedHashMap<>();
        private final List<String> missing = new ArrayList<>();

        private Fields(boolean complete, Set<String> cleared) {
            this.complete = complete;
            this.cleared = cleared;
        }

        void required(String field, Object value) {
            if (value != null) {
                values.put(field, value.toString());
            } else if (complete) {
                missing.add("--" + kebab(field));
            }
        }

        void flag(String field, Boolean value) {
            if (value != null) {
                values.put(field, value.toString());
            } else if (complete) {
                missing.add("--[no-]" + kebab(field));
            }
        }

        void nullable(String field, Object value) {
            boolean clear = cleared.contains(field);
            if (value != null && clear) {
                throw new IllegalArgumentException(
                    "--" + kebab(field) + " and --clear-" + kebab(field) + " are mutually exclusive");
            }
            if (value != null) {
                values.put(field, value.toString());
            } else if (complete || clear) {
                values.put(field, null);
            }
        }

        void machineTypes(List<String> entries, MachineTypes syntax) {
            boolean clear = cleared.contains("machineTypeMapping");
            if (!entries.isEmpty() && clear) {
                throw new IllegalArgumentException("--machine-type and --clear-machine-types are mutually exclusive");
            }
            if (!entries.isEmpty()) {
                values.put("machineTypeMapping", syntax.parse(entries));
            } else if (complete || clear) {
                values.put("machineTypeMapping", null);
            }
        }

        private static String kebab(String field) {
            return field.replaceAll("([A-Z])", "-$1").toLowerCase();
        }
    }

    static final class MachineTypes {

        static final MachineTypes INSTANCE_TYPE = new MachineTypes(List.of("type"), false);
        static final MachineTypes QEMU_SHAPE = new MachineTypes(List.of("memory-mb", "disk-gb"), true);
        static final MachineTypes CONTAINER_SHAPE = new MachineTypes(List.of("memory-mb"), true);

        private static final String CPU_COUNT = "cpu-count";

        private final List<String> parts;
        private final boolean shape;

        private MachineTypes(List<String> parts, boolean shape) {
            this.parts = parts;
            this.shape = shape;
        }

        Map<String, Object> parse(List<String> entries) {
            Map<String, Object> mapping = new LinkedHashMap<>();
            for (String raw : entries) {
                String entry = raw.strip();
                if (entry.isEmpty()) {
                    throw new IllegalArgumentException("empty --machine-type entry");
                }
                Map<String, String> given = new LinkedHashMap<>();
                for (String part : entry.split(",", -1)) {
                    int eq = part.indexOf('=');
                    String key = (eq < 0 ? part : part.substring(0, eq)).strip();
                    if (eq < 0 || !(key.equals(CPU_COUNT) || parts.contains(key))) {
                        throw invalid("unknown part '" + key + "'", entry);
                    }
                    if (given.put(key, part.substring(eq + 1).strip()) != null) {
                        throw invalid("duplicate part '" + key + "'", entry);
                    }
                }
                String cpuCount = Integer.toString(positive(given, CPU_COUNT, entry));
                if (mapping.containsKey(cpuCount)) {
                    throw invalid("cpu-count " + cpuCount + " given twice", entry);
                }
                mapping.put(cpuCount, shape ? shapeOf(given, entry) : string(given, parts.getFirst(), entry));
            }
            return mapping;
        }

        private Map<String, Object> shapeOf(Map<String, String> given, String entry) {
            Map<String, Object> shapeMap = new LinkedHashMap<>();
            for (String part : parts) {
                shapeMap.put(camel(part), Integer.toString(positive(given, part, entry)));
            }
            return shapeMap;
        }

        private static String camel(String part) {
            int dash = part.indexOf('-');
            return dash < 0 ? part
                : part.substring(0, dash) + Character.toUpperCase(part.charAt(dash + 1)) + part.substring(dash + 2);
        }

        private static String string(Map<String, String> given, String part, String entry) {
            String value = given.get(part);
            if (value == null || value.isEmpty()) {
                throw invalid("missing part '" + part + "'", entry);
            }
            return value;
        }

        private static int positive(Map<String, String> given, String part, String entry) {
            String value = string(given, part, entry);
            try {
                int parsed = Integer.parseInt(value);
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException notAnInteger) {
                // reported below
            }
            throw invalid(part + " must be a positive integer, got '" + value + "'", entry);
        }

        private static IllegalArgumentException invalid(String problem, String entry) {
            return new IllegalArgumentException("--machine-type: " + problem + " in '" + entry + "'");
        }
    }

    /** The options of the provider types that can pull through Woodshed. */
    abstract static class ThroughWoodshed extends ProviderOptions {

        @CommandLine.Option(names = "--woodshed-url",
            description = "Woodshed image cache as the grove's image pulls reach it; omitted on add uses the "
                + "server's orchard.woodshed.url, off if that is unset")
        String woodshedUrl;

        @CommandLine.Option(names = "--woodshed-registries",
            description = "Comma-separated registries pulled through Woodshed; "
                + "omitted on add uses the server's orchard.woodshed.registries, "
                + "else docker.io,mcr.microsoft.com,ghcr.io")
        String woodshedRegistries;

        void woodshed(Fields f) {
            f.nullable("woodshedUrl", woodshedUrl);
            f.nullable("woodshedRegistries", woodshedRegistries);
        }
    }

    static final class QemuLocal extends ThroughWoodshed {

        @CommandLine.Option(names = "--qemu-binary", description = "qemu-system binary")
        Path qemuBinary;

        @CommandLine.Option(names = "--qemu-img-binary", description = "qemu-img binary")
        Path qemuImgBinary;

        @CommandLine.Option(names = "--base-image-path", description = "Base VM image")
        Path baseImagePath;

        @CommandLine.Option(names = "--vm-storage-path", description = "Directory for VM overlays")
        Path vmStoragePath;

        @CommandLine.Option(names = "--cloud-init-template-path", description = "cloud-init template")
        Path cloudInitTemplatePath;

        @CommandLine.Option(names = "--ssh-port-range-start", description = "First host SSH port")
        Integer sshPortRangeStart;

        @CommandLine.Option(names = "--ssh-port-range-end", description = "Last host SSH port")
        Integer sshPortRangeEnd;

        @CommandLine.Option(names = "--vnc-port-range-start", description = "First VNC port")
        Integer vncPortRangeStart;

        @CommandLine.Option(names = "--machine-type", paramLabel = "cpu-count=N,memory-mb=N,disk-gb=N",
            description = "VM shape for a CPU count (repeatable); omitted on add uses the defaults")
        List<String> machineTypes = new ArrayList<>();

        @CommandLine.Option(names = "--enable-kvm", negatable = true, description = "Use KVM acceleration")
        Boolean enableKvm;

        @CommandLine.Option(names = "--ssh-public-key", description = "Public key injected into VMs")
        String sshPublicKey;

        @CommandLine.Option(names = "--serial-output", description = "Serial console output target")
        String serialOutput;

        @CommandLine.Option(names = "--auto-provision", negatable = true,
            description = "Provision the base image when missing")
        Boolean autoProvision;

        @CommandLine.Option(names = "--ssh-key-path", description = "Orchard private SSH key")
        Path sshKeyPath;

        @Override
        void collect(Fields f) {
            f.required("qemuBinary", qemuBinary);
            f.required("qemuImgBinary", qemuImgBinary);
            f.required("baseImagePath", baseImagePath);
            f.required("vmStoragePath", vmStoragePath);
            f.required("cloudInitTemplatePath", cloudInitTemplatePath);
            f.required("sshPortRangeStart", sshPortRangeStart);
            f.required("sshPortRangeEnd", sshPortRangeEnd);
            f.required("vncPortRangeStart", vncPortRangeStart);
            f.machineTypes(machineTypes, MachineTypes.QEMU_SHAPE);
            f.flag("enableKvm", enableKvm);
            f.required("sshPublicKey", sshPublicKey);
            f.required("serialOutput", serialOutput);
            f.flag("autoProvision", autoProvision);
            f.nullable("sshKeyPath", sshKeyPath);
            woodshed(f);
        }
    }

    static final class AwsEc2 extends ThroughWoodshed {

        enum IpMode { AUTO, PUBLIC, PRIVATE }

        @CommandLine.Option(names = "--region", description = "AWS region, e.g. us-east-1")
        String region;

        @CommandLine.Option(names = "--ami-id", description = "Base VM image")
        String amiId;

        @CommandLine.Option(names = "--key-pair-name", description = "EC2 key pair matching --ssh-key-path")
        String keyPairName;

        @CommandLine.Option(names = "--security-group-id", description = "Security group allowing SSH")
        String securityGroupId;

        @CommandLine.Option(names = "--subnet-id", description = "VPC subnet")
        String subnetId;

        @CommandLine.Option(names = "--machine-type", paramLabel = "cpu-count=N,type=T",
            description = "Instance type for a CPU count (repeatable); omitted on add uses the defaults")
        List<String> machineTypes = new ArrayList<>();

        @CommandLine.Option(names = "--ip-mode", description = "One of ${COMPLETION-CANDIDATES}")
        IpMode ipMode;

        @CommandLine.Option(names = "--ssh-key-path", description = "Orchard private SSH key")
        Path sshKeyPath;

        @Override
        void collect(Fields f) {
            f.required("region", region);
            f.required("amiId", amiId);
            f.required("keyPairName", keyPairName);
            f.required("securityGroupId", securityGroupId);
            f.required("subnetId", subnetId);
            f.machineTypes(machineTypes, MachineTypes.INSTANCE_TYPE);
            f.required("ipMode", ipMode);
            f.nullable("sshKeyPath", sshKeyPath);
            woodshed(f);
        }
    }

    static final class AzureVm extends ProviderOptions {

        @CommandLine.Option(names = "--subscription-id", description = "Azure subscription id")
        String subscriptionId;

        @CommandLine.Option(names = "--resource-group", description = "Resource group for VM management")
        String resourceGroup;

        @CommandLine.Option(names = "--location", description = "Azure region, e.g. eastus")
        String location;

        @CommandLine.Option(names = "--machine-type", paramLabel = "cpu-count=N,type=T",
            description = "VM size for a CPU count (repeatable); omitted on add uses the defaults")
        List<String> machineTypes = new ArrayList<>();

        @Override
        void collect(Fields f) {
            f.required("subscriptionId", subscriptionId);
            f.required("resourceGroup", resourceGroup);
            f.required("location", location);
            f.machineTypes(machineTypes, MachineTypes.INSTANCE_TYPE);
        }
    }

    static final class GcpCompute extends ProviderOptions {

        @CommandLine.Option(names = "--project", description = "GCP project id")
        String project;

        @CommandLine.Option(names = "--zone", description = "GCP zone, e.g. us-central1-a")
        String zone;

        @CommandLine.Option(names = "--machine-type", paramLabel = "cpu-count=N,type=T",
            description = "Machine type for a CPU count (repeatable); omitted on add uses the defaults")
        List<String> machineTypes = new ArrayList<>();

        @CommandLine.Option(names = "--image-family", description = "Image family, e.g. ubuntu-2204-lts")
        String imageFamily;

        @CommandLine.Option(names = "--image-project", description = "Project hosting the image family")
        String imageProject;

        @Override
        void collect(Fields f) {
            f.required("project", project);
            f.required("zone", zone);
            f.machineTypes(machineTypes, MachineTypes.INSTANCE_TYPE);
            f.required("imageFamily", imageFamily);
            f.required("imageProject", imageProject);
        }
    }

    static final class Container extends ProviderOptions {

        @CommandLine.Option(names = "--workspace-root", description = "Host directory holding plot workspaces; omitted on add uses ~/.orchard/plots on the server")
        Path workspaceRoot;

        @CommandLine.Option(names = "--engine-url",
            description = "unix:// or tcp:// engine endpoint; omitted on add uses the environment's engine")
        String engineUrl;

        @CommandLine.Option(names = "--machine-type", paramLabel = "cpu-count=N,memory-mb=N",
            description = "Memory for a CPU count (repeatable); omitted on add uses the defaults")
        List<String> machineTypes = new ArrayList<>();

        @Override
        void collect(Fields f) {
            f.nullable("workspaceRoot", workspaceRoot);
            f.nullable("engineUrl", engineUrl);
            f.machineTypes(machineTypes, MachineTypes.CONTAINER_SHAPE);
        }
    }

    static final class Kubernetes extends ThroughWoodshed {

        @CommandLine.Option(names = "--namespace", description = "Namespace for grove pods and volumes")
        String namespace;

        @CommandLine.Option(names = "--builder-image",
            description = "Image plant pods start from; omitted on add uses ubuntu:latest")
        String builderImage;

        @CommandLine.Option(names = "--buildkit-image",
            description = "Rootless BuildKit image of plant pods; omitted on add uses moby/buildkit:rootless")
        String buildkitImage;

        @CommandLine.Option(names = "--pause-image",
            description = "Image of grove pods; omitted on add uses registry.k8s.io/pause:3.10.1")
        String pauseImage;

        @CommandLine.Option(names = "--ready-timeout-seconds",
            description = "Wait for a pod to become Ready; omitted on add uses 300")
        Integer readyTimeoutSeconds;

        @CommandLine.Option(names = "--setup-timeout-seconds",
            description = "Limit on installing a plant pod's tools and reading a compose project; "
                + "omitted on add uses 900")
        Integer setupTimeoutSeconds;

        @CommandLine.Option(names = "--build-timeout-seconds",
            description = "Limit on each build, unpack or lifecycle command, and lifetime of plant pods; "
                + "omitted on add uses 3600")
        Integer buildTimeoutSeconds;

        @CommandLine.Option(names = "--delete-timeout-seconds",
            description = "Wait for a deleted pod or volume claim to be gone; omitted on add uses 120")
        Integer deleteTimeoutSeconds;

        @CommandLine.Option(names = "--close-drain-timeout-seconds",
            description = "Wait for work in flight before a replaced or removed instance's connections are "
                + "released; omitted on add uses 600")
        Integer closeDrainTimeoutSeconds;

        @CommandLine.Option(names = "--api-retries",
            description = "Repeats of a Kubernetes API call that may be made again, 0 for none; omitted on add uses 5")
        Integer apiRetries;

        @CommandLine.Option(names = "--api-retry-delay-millis",
            description = "Wait before the first repeat, doubled for each later one; omitted on add uses 100")
        Integer apiRetryDelayMillis;

        @CommandLine.Option(names = "--api-retry-timeout-seconds",
            description = "No repeat's wait starts that would take a call past this; omitted on add uses 8")
        Integer apiRetryTimeoutSeconds;

        @CommandLine.Option(names = "--storage-class",
            description = "StorageClass of grove volumes; omitted on add uses the cluster default")
        String storageClass;

        @CommandLine.Option(names = "--kubeconfig",
            description = "kubeconfig path on the server; omitted on add uses the in-cluster ServiceAccount, "
                + "then the environment's kubeconfig")
        String kubeconfig;

        @Override
        void collect(Fields f) {
            f.required("namespace", namespace);
            f.nullable("builderImage", builderImage);
            f.nullable("buildkitImage", buildkitImage);
            f.nullable("pauseImage", pauseImage);
            f.nullable("storageClass", storageClass);
            f.nullable("kubeconfig", kubeconfig);
            f.nullable("readyTimeoutSeconds", readyTimeoutSeconds);
            f.nullable("setupTimeoutSeconds", setupTimeoutSeconds);
            f.nullable("buildTimeoutSeconds", buildTimeoutSeconds);
            f.nullable("deleteTimeoutSeconds", deleteTimeoutSeconds);
            f.nullable("closeDrainTimeoutSeconds", closeDrainTimeoutSeconds);
            f.nullable("apiRetries", apiRetries);
            f.nullable("apiRetryDelayMillis", apiRetryDelayMillis);
            f.nullable("apiRetryTimeoutSeconds", apiRetryTimeoutSeconds);
            woodshed(f);
        }
    }
}
