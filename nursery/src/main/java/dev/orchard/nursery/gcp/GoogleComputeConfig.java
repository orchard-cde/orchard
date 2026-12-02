package dev.orchard.nursery.gcp;

import dev.orchard.nursery.MachineTypes;
import dev.orchard.nursery.ProviderConfiguration;
import java.util.Map;

/**
 * Configuration for the GCP Compute Engine seedling provider.
 *
 * @param project            GCP project ID
 * @param zone               GCP zone (e.g., "us-central1-a")
 * @param machineTypeMapping Maps CPU core count to GCP machine types (e.g., 2 -> "e2-standard-2")
 * @param imageFamily        Image family for the base VM image (e.g., "ubuntu-2204-lts")
 * @param imageProject       GCP project hosting the image family (e.g., "ubuntu-os-cloud")
 */
public record GoogleComputeConfig(
    String project,
    String zone,
    Map<Integer, String> machineTypeMapping,
    String imageFamily,
    String imageProject
) implements ProviderConfiguration<GoogleComputeGroveProvider>, MachineTypes<String> {

    static final Map<Integer, String> DEFAULT_MACHINE_TYPES = Map.of(
        2, "e2-standard-2",
        4, "e2-standard-4",
        8, "e2-standard-8"
    );

    public GoogleComputeConfig {
        if (machineTypeMapping == null) {
            machineTypeMapping = DEFAULT_MACHINE_TYPES;
        }
    }

    @Override
    public String defaultMachineType() {
        return DEFAULT_MACHINE_TYPES.get(2);
    }

    /**
     * Returns the fully-qualified machine type URL.
     */
    public String machineTypeUrl(int cpuCores) {
        return "zones/%s/machineTypes/%s".formatted(zone, machineType(cpuCores));
    }

    /**
     * Returns the source image URL for the configured image family.
     */
    public String sourceImageUrl() {
        return "projects/%s/global/images/family/%s".formatted(imageProject, imageFamily);
    }
}
