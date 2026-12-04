package dev.orchard.e2e;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class QemuInstanceConfigTest {

    private static final String[] PROPERTIES = {
        "orchard.qemu.qemu-binary", "orchard.qemu.qemu-img-binary", "orchard.qemu.base-image-path"};

    private final Map<String, String> saved = new LinkedHashMap<>();

    @BeforeEach
    void saveAndClearProperties() {
        for (String property : PROPERTIES) {
            String value = System.getProperty(property);
            if (value != null) {
                saved.put(property, value);
            }
            System.clearProperty(property);
        }
    }

    @AfterEach
    void restoreProperties() {
        for (String property : PROPERTIES) {
            System.clearProperty(property);
        }
        saved.forEach(System::setProperty);
    }

    @Test
    void withoutPropertiesOnlyTheFourConstantsDiffer() {
        Map<String, Object> seeded = seeded();

        Map<String, Object> config = QemuInstanceConfig.e2e(seeded);

        Map<String, Object> expected = new LinkedHashMap<>(seeded);
        expected.put("vmStoragePath", "/tmp/orchard-e2e/vms");
        expected.put("serialOutput", "file");
        expected.put("sshPortRangeStart", "49200");
        expected.put("sshPortRangeEnd", "49299");
        assertThat(config).isEqualTo(expected);
        assertThat(seeded).as("the seeded map is not mutated").isEqualTo(seeded());
    }

    @Test
    void blankPropertiesKeepTheSeededValues() {
        System.setProperty("orchard.qemu.qemu-binary", " ");
        System.setProperty("orchard.qemu.base-image-path", "");

        Map<String, Object> config = QemuInstanceConfig.e2e(seeded());

        assertThat(config).containsEntry("qemuBinary", "/seeded/qemu")
            .containsEntry("baseImagePath", "/seeded/base.qcow2");
    }

    @Test
    void setPropertiesOverrideTheSeededValues() {
        System.setProperty("orchard.qemu.qemu-binary", "/opt/qemu");
        System.setProperty("orchard.qemu.qemu-img-binary", "/opt/qemu-img");
        System.setProperty("orchard.qemu.base-image-path", "/opt/base.qcow2");

        Map<String, Object> config = QemuInstanceConfig.e2e(seeded());

        assertThat(config).containsEntry("qemuBinary", "/opt/qemu")
            .containsEntry("qemuImgBinary", "/opt/qemu-img")
            .containsEntry("baseImagePath", "/opt/base.qcow2");
    }

    private static Map<String, Object> seeded() {
        Map<String, Object> seeded = new LinkedHashMap<>();
        seeded.put("qemuBinary", "/seeded/qemu");
        seeded.put("qemuImgBinary", "/seeded/qemu-img");
        seeded.put("baseImagePath", "/seeded/base.qcow2");
        seeded.put("vmStoragePath", "/seeded/vms");
        seeded.put("serialOutput", "none");
        seeded.put("sshPortRangeStart", "49152");
        seeded.put("sshPortRangeEnd", "49999");
        seeded.put("autoProvision", "true");
        return seeded;
    }
}
