package dev.orchard.nursery;

import java.util.Map;

/**
 * Maps a seedling's CPU count to the substrate's shape; the cloud providers consume it today, QEMU and
 * container entries are consumed once {@code GroveProvider.sizes()} reads the instance (cutover).
 */
public interface MachineTypes<T> {

    Map<Integer, T> machineTypeMapping();

    T defaultMachineType();

    default T machineType(int cpuCores) {
        return machineTypeMapping().getOrDefault(cpuCores, defaultMachineType());
    }
}
