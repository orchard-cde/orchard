package dev.orchard.nursery.qemu;

import dev.orchard.core.model.PlotResources;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfigurations;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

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
    void platformDefaultsAndBuilder_machineTypeMappingEqualsPlotSizesDefault() {
        assertThat(QemuConfig.platformDefaults().machineTypeMapping()).isEqualTo(PLOT_SIZES);
        assertThat(QemuConfig.builder().build().machineTypeMapping()).isEqualTo(PLOT_SIZES);
    }

    @Test
    void platformDefaults_bindCleanly() {
        QemuConfig defaults = QemuConfig.platformDefaults();

        assertThat(ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, ProviderConfigurations.toConfig(defaults)))
            .isEqualTo(defaults);
    }

    @Test
    void platformDefaults_pathsMatchApplicationYmlValues() {
        QemuConfig defaults = QemuConfig.platformDefaults();

        assertThat(defaults.baseImagePath()).isEqualTo(Path.of("/tmp/orchard/images/base.qcow2"));
        assertThat(defaults.vmStoragePath())
            .isEqualTo(Path.of(System.getProperty("user.home"), ".orchard", "data", "vms"));
        assertThat(defaults.cloudInitTemplatePath()).isEqualTo(Path.of("/tmp/orchard/cloud-init"));
        assertThat(defaults.sshPortRangeStart()).isEqualTo(49152);
        assertThat(defaults.sshPortRangeEnd()).isEqualTo(49999);
        assertThat(defaults.vncPortRangeStart()).isEqualTo(5900);
        assertThat(defaults.sshPublicKey()).isEmpty();
        assertThat(defaults.autoProvision()).isTrue();
    }

    @Test
    void platformDefaults_takePlatformValuesFromQemuPlatformDefaults() {
        QemuConfig defaults = QemuConfig.platformDefaults();

        assertThat(defaults.qemuBinary()).isEqualTo(QemuPlatformDefaults.defaultQemuBinary());
        assertThat(defaults.qemuImgBinary()).isEqualTo(QemuPlatformDefaults.defaultQemuImgBinary());
        assertThat(defaults.enableKvm()).isEqualTo(QemuPlatformDefaults.defaultEnableKvm());
        assertThat(defaults.serialOutput()).isEqualTo(QemuPlatformDefaults.defaultSerialOutput());
        assertThat(defaults.sshKeyPath()).isEqualTo(QemuPlatformDefaults.defaultSshKeyPath());
    }

    @Test
    void platformDefaultsAndBuilder_woodshedIsOffWithDefaultRegistries() {
        for (QemuConfig config : new QemuConfig[] {QemuConfig.platformDefaults(), QemuConfig.builder().build()}) {
            assertThat(config.woodshedUrl()).isNull();
            assertThat(config.woodshedRegistries()).isNull();
            assertThat(config.woodshedRegistriesOrDefault()).isEqualTo("docker.io,mcr.microsoft.com,ghcr.io");
        }
    }

    @Test
    void builder_woodshedSettings_areApplied() {
        QemuConfig config = QemuConfig.builder()
            .woodshedUrl("http://10.0.2.2:5050/")
            .woodshedRegistries("quay.io")
            .build();

        assertThat(config.woodshedUrl()).isEqualTo("http://10.0.2.2:5050");
        assertThat(config.woodshedRegistries()).isEqualTo("quay.io");
    }

    @Test
    void nullMachineTypeMapping_usesPlotSizesDefault() {
        assertThat(QemuConfig.builder().machineTypeMapping(null).build().machineTypeMapping()).isEqualTo(PLOT_SIZES);
    }

    @Test
    void machineType_unmappedCount_fallsBackToSmall() {
        PlotResources small = PlotSizes.DEFAULT.small();

        assertThat(QemuConfig.platformDefaults().machineType(3))
            .isEqualTo(new QemuConfig.MachineShape(small.memoryMb(), small.diskGb()));
    }

    @Test
    void builder_machineTypeMapping_overridesDefault() {
        Map<Integer, QemuConfig.MachineShape> mapping = Map.of(2, new QemuConfig.MachineShape(1024, 10));

        assertThat(QemuConfig.builder().machineTypeMapping(mapping).build().machineTypeMapping()).isEqualTo(mapping);
    }
}
