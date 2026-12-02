package dev.orchard.nursery.azure;

import dev.orchard.nursery.MachineTypes;
import dev.orchard.nursery.ProviderConfiguration;
import java.util.Map;

/**
 * Configuration for the Azure VM seedling provider.
 *
 * @param subscriptionId     Azure subscription ID
 * @param resourceGroup      Azure resource group for VM management
 * @param location           Azure region (e.g., "eastus")
 * @param machineTypeMapping Maps CPU core count to Azure VM sizes (e.g., 2 -> "Standard_B2s")
 */
public record AzureConfig(
    String subscriptionId,
    String resourceGroup,
    String location,
    Map<Integer, String> machineTypeMapping
) implements ProviderConfiguration<AzureVmGroveProvider>, MachineTypes<String> {

    static final Map<Integer, String> DEFAULT_MACHINE_TYPES = Map.of(
        2, "Standard_B2s",
        4, "Standard_B4ms",
        8, "Standard_D8s_v3"
    );

    public AzureConfig {
        if (machineTypeMapping == null) {
            machineTypeMapping = DEFAULT_MACHINE_TYPES;
        }
    }

    @Override
    public String defaultMachineType() {
        return DEFAULT_MACHINE_TYPES.get(2);
    }
}
