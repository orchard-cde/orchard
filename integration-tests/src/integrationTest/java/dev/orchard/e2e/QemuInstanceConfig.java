package dev.orchard.e2e;

import java.util.LinkedHashMap;
import java.util.Map;

import static dev.orchard.e2e.E2ETestConstants.E2E_SERIAL_OUTPUT;
import static dev.orchard.e2e.E2ETestConstants.E2E_SSH_PORT_RANGE_END;
import static dev.orchard.e2e.E2ETestConstants.E2E_SSH_PORT_RANGE_START;
import static dev.orchard.e2e.E2ETestConstants.E2E_VM_STORAGE_PATH;

final class QemuInstanceConfig {

    private QemuInstanceConfig() {}

    static Map<String, Object> e2e(Map<String, Object> seeded) {
        Map<String, Object> config = new LinkedHashMap<>(seeded);
        config.put("vmStoragePath", E2E_VM_STORAGE_PATH);
        config.put("serialOutput", E2E_SERIAL_OUTPUT);
        config.put("sshPortRangeStart", String.valueOf(E2E_SSH_PORT_RANGE_START));
        config.put("sshPortRangeEnd", String.valueOf(E2E_SSH_PORT_RANGE_END));
        overrideFromProperty(config, "qemuBinary", "orchard.qemu.qemu-binary");
        overrideFromProperty(config, "qemuImgBinary", "orchard.qemu.qemu-img-binary");
        overrideFromProperty(config, "baseImagePath", "orchard.qemu.base-image-path");
        return config;
    }

    private static void overrideFromProperty(Map<String, Object> config, String key, String property) {
        String value = System.getProperty(property);
        if (value != null && !value.isBlank()) {
            config.put(key, value);
        }
    }
}
