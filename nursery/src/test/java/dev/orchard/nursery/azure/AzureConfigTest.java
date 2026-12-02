package dev.orchard.nursery.azure;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AzureConfigTest {

    @Test
    void nullMachineTypeMapping_usesDefaults() {
        AzureConfig config = new AzureConfig("sub", "rg", "eastus", null);

        assertThat(config.machineTypeMapping())
            .isEqualTo(AzureConfig.DEFAULT_MACHINE_TYPES)
            .isEqualTo(Map.of(2, "Standard_B2s", 4, "Standard_B4ms", 8, "Standard_D8s_v3"));
        assertThat(config.machineType(2)).isEqualTo("Standard_B2s");
        assertThat(config.machineType(3)).isEqualTo("Standard_B2s");
    }

    @Test
    void givenMachineTypeMapping_kept() {
        AzureConfig config = new AzureConfig("sub", "rg", "eastus", Map.of(4, "Standard_D4s_v3"));

        assertThat(config.machineTypeMapping()).isEqualTo(Map.of(4, "Standard_D4s_v3"));
    }
}
