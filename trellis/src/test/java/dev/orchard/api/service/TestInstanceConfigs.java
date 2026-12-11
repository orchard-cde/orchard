package dev.orchard.api.service;

import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.nursery.qemu.QemuConfig;

import java.util.LinkedHashMap;
import java.util.Map;

final class TestInstanceConfigs {

    private TestInstanceConfigs() {
    }

    static Map<String, Object> qemuConfig(String vmStoragePath) {
        Map<String, Object> config = new LinkedHashMap<>(ProviderConfigurations.toConfig(QemuConfig.platformDefaults()));
        config.put("vmStoragePath", vmStoragePath);
        return config;
    }

    static Map<String, Object> containerConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("workspaceRoot", "/tmp/plots");
        config.put("engineUrl", null);
        config.put("machineTypeMapping", Map.of("2", Map.of("memoryMb", "4096")));
        return config;
    }

    static Map<String, Object> ec2Config(String region) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("region", region);
        config.put("amiId", "ami-1");
        config.put("keyPairName", "kp");
        config.put("securityGroupId", "sg-1");
        config.put("subnetId", "subnet-1");
        config.put("machineTypeMapping", null);
        config.put("ipMode", "AUTO");
        config.put("sshKeyPath", "/tmp/key");
        return config;
    }
}
