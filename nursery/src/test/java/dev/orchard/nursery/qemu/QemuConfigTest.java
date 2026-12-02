package dev.orchard.nursery.qemu;

import dev.orchard.core.model.PlotResources;
import dev.orchard.core.model.PlotSizes;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class QemuConfigTest {

    private static final Map<Integer, QemuConfig.MachineShape> PLOT_SIZES =
        Stream.of(PlotSizes.DEFAULT.small(), PlotSizes.DEFAULT.medium(), PlotSizes.DEFAULT.large())
            .collect(Collectors.toMap(PlotResources::cpuCores,
                r -> new QemuConfig.MachineShape(r.memoryMb(), r.diskGb())));

    @Test
    void defaultsAndBuilder_machineTypeMappingEqualsPlotSizesDefault() {
        assertThat(QemuConfig.defaults().machineTypeMapping()).isEqualTo(PLOT_SIZES);
        assertThat(QemuConfig.builder().build().machineTypeMapping()).isEqualTo(PLOT_SIZES);
    }

    @Test
    void nullMachineTypeMapping_usesPlotSizesDefault() {
        assertThat(QemuConfig.builder().machineTypeMapping(null).build().machineTypeMapping()).isEqualTo(PLOT_SIZES);
    }

    @Test
    void machineType_unmappedCount_fallsBackToSmall() {
        PlotResources small = PlotSizes.DEFAULT.small();

        assertThat(QemuConfig.defaults().machineType(3))
            .isEqualTo(new QemuConfig.MachineShape(small.memoryMb(), small.diskGb()));
    }

    @Test
    void builder_machineTypeMapping_overridesDefault() {
        Map<Integer, QemuConfig.MachineShape> mapping = Map.of(2, new QemuConfig.MachineShape(1024, 10));

        assertThat(QemuConfig.builder().machineTypeMapping(mapping).build().machineTypeMapping()).isEqualTo(mapping);
    }
}
