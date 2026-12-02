package dev.orchard.nursery;

import java.util.Map;

/** Maps a seedling's CPU count to the provider's native machine type, falling back to the provider's default. */
public interface MachineTypes {

    Map<Integer, String> machineTypeMapping();

    String defaultMachineType();

    default String machineType(int cpuCores) {
        return machineTypeMapping().getOrDefault(cpuCores, defaultMachineType());
    }
}
