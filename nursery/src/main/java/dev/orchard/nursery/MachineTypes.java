package dev.orchard.nursery;

import java.util.Map;

/** Maps a seedling's CPU count to the substrate's machine type; an unmapped count gets {@link #defaultMachineType()}. */
public interface MachineTypes<T> {

    Map<Integer, T> machineTypeMapping();

    T defaultMachineType();

    default T machineType(int cpuCores) {
        return machineTypeMapping().getOrDefault(cpuCores, defaultMachineType());
    }
}
