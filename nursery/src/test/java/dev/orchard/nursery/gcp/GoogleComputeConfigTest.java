package dev.orchard.nursery.gcp;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GoogleComputeConfigTest {

    @Test
    void nullMachineTypeMapping_usesDefaults() {
        GoogleComputeConfig config =
            new GoogleComputeConfig("p", "us-central1-a", null, "ubuntu-2204-lts", "ubuntu-os-cloud");

        assertThat(config.machineTypeMapping())
            .isEqualTo(GoogleComputeConfig.DEFAULT_MACHINE_TYPES)
            .isEqualTo(Map.of(2, "e2-standard-2", 4, "e2-standard-4", 8, "e2-standard-8"));
        assertThat(config.machineType(2)).isEqualTo("e2-standard-2");
        assertThat(config.machineType(3)).isEqualTo("e2-standard-2");
    }

    @Test
    void givenMachineTypeMapping_kept() {
        GoogleComputeConfig config = new GoogleComputeConfig("p", "z", Map.of(4, "n2-standard-4"), "f", "ip");

        assertThat(config.machineTypeMapping()).isEqualTo(Map.of(4, "n2-standard-4"));
    }
}
