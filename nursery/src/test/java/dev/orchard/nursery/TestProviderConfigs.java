package dev.orchard.nursery;

import dev.orchard.core.model.ProviderType;

import java.util.LinkedHashMap;
import java.util.Map;

final class TestProviderConfigs {

    private TestProviderConfigs() {
    }

    static Map<String, Object> full(ProviderType type) {
        Map<String, Object> config = new LinkedHashMap<>();
        switch (type) {
            case QEMU_LOCAL -> {
                config.put("qemuBinary", "/usr/bin/qemu-system-x86_64");
                config.put("qemuImgBinary", "/usr/bin/qemu-img");
                config.put("baseImagePath", "/var/lib/orchard/images/base.qcow2");
                config.put("vmStoragePath", "/var/lib/orchard/vms");
                config.put("cloudInitTemplatePath", "/etc/orchard/cloud-init");
                config.put("sshPortRangeStart", "49152");
                config.put("sshPortRangeEnd", "49999");
                config.put("vncPortRangeStart", "5900");
                config.put("machineTypeMapping", new LinkedHashMap<>(Map.of(
                    "2", shape("4096", "50"), "4", shape("8192", "100"), "8", shape("16384", "200"))));
                config.put("enableKvm", "true");
                config.put("sshPublicKey", "ssh-ed25519 AAAA test");
                config.put("serialOutput", "stdio");
                config.put("autoProvision", "true");
                config.put("sshKeyPath", "/home/orchard/.ssh/id_ed25519");
                config.put("woodshedUrl", "http://10.0.2.2:5050");
                config.put("woodshedRegistries", "docker.io,ghcr.io");
            }
            case AWS_EC2 -> {
                config.put("region", "us-east-1");
                config.put("amiId", "ami-0123456789abcdef0");
                config.put("keyPairName", "orchard");
                config.put("securityGroupId", "sg-0123456789abcdef0");
                config.put("subnetId", "subnet-0123456789abcdef0");
                config.put("machineTypeMapping", new LinkedHashMap<>(Map.of("2", "t3.small", "4", "t3.medium")));
                config.put("ipMode", "AUTO");
                config.put("sshKeyPath", "/home/orchard/.ssh/orchard");
                config.put("woodshedUrl", "http://cache.internal:5050");
                config.put("woodshedRegistries", "docker.io,ghcr.io");
            }
            case AZURE_VM -> {
                config.put("subscriptionId", "00000000-0000-0000-0000-000000000000");
                config.put("resourceGroup", "orchard-rg");
                config.put("location", "eastus");
                config.put("machineTypeMapping", new LinkedHashMap<>(Map.of("2", "Standard_B2s")));
            }
            case GCP_COMPUTE -> {
                config.put("project", "orchard-project");
                config.put("zone", "us-central1-a");
                config.put("machineTypeMapping", new LinkedHashMap<>(Map.of("2", "e2-standard-2")));
                config.put("imageFamily", "ubuntu-2204-lts");
                config.put("imageProject", "ubuntu-os-cloud");
            }
            case CONTAINER -> {
                config.put("workspaceRoot", "/var/lib/orchard/plots");
                config.put("engineUrl", "unix:///run/podman/podman.sock");
                config.put("machineTypeMapping", new LinkedHashMap<>(Map.of(
                    "2", new LinkedHashMap<>(Map.of("memoryMb", "4096")),
                    "4", new LinkedHashMap<>(Map.of("memoryMb", "8192")))));
            }
            case KUBERNETES -> {
                config.put("namespace", "orchard-groves");
                config.put("builderImage", "ubuntu:26.04");
                config.put("buildkitImage", "moby/buildkit:v0.35.2-rootless");
                config.put("pauseImage", "registry.k8s.io/pause:3.9");
                config.put("storageClass", "standard");
                config.put("kubeconfig", null);
                config.put("readyTimeoutSeconds", "60");
                config.put("setupTimeoutSeconds", "600");
                config.put("buildTimeoutSeconds", "1800");
                config.put("deleteTimeoutSeconds", "30");
                config.put("closeDrainTimeoutSeconds", "90");
                config.put("woodshedUrl", "http://woodshed.woodshed.svc:5050");
                config.put("woodshedRegistries", "docker.io,ghcr.io");
            }
        }
        return config;
    }

    private static Map<String, Object> shape(String memoryMb, String diskGb) {
        return new LinkedHashMap<>(Map.of("memoryMb", memoryMb, "diskGb", diskGb));
    }
}
