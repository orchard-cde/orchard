package dev.orchard.nursery.container;

import dev.orchard.core.model.PlotResources;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfigurations;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class ContainerConfigTest {

    private static final Map<Integer, ContainerConfig.MachineShape> PLOT_SIZES =
        Stream.of(PlotSizes.DEFAULT.small(), PlotSizes.DEFAULT.medium(), PlotSizes.DEFAULT.large())
            .collect(Collectors.toMap(PlotResources::cpuCores, r -> new ContainerConfig.MachineShape(r.memoryMb())));

    private static ContainerConfig bind(Map<String, String> properties) {
        return new Binder(new MapConfigurationPropertySource(properties))
            .bindOrCreate("orchard.nursery.container", ContainerConfig.class);
    }

    @Test
    void unset_defaultsWorkspaceRootUnderUserHomeAndNoEngineUrl() {
        ContainerConfig config = bind(Map.of());

        assertThat(config.workspaceRoot()).isEqualTo(Path.of(System.getProperty("user.home"), ".orchard", "plots"));
        assertThat(config.engineUrl()).isNull();
        assertThat(config.machineTypeMapping()).isEqualTo(PLOT_SIZES);
        assertThat(config.machineType(3))
            .isEqualTo(new ContainerConfig.MachineShape(PlotSizes.DEFAULT.small().memoryMb()));
    }

    @Test
    void defaults_bindCleanly() {
        ContainerConfig defaults = ContainerConfig.defaults();

        assertThat(defaults.workspaceRoot())
            .isEqualTo(Path.of(System.getProperty("user.home"), ".orchard", "plots"));
        assertThat(defaults.engineUrl()).isNull();
        assertThat(ProviderConfigurations.bind(ProviderType.CONTAINER, ProviderConfigurations.toConfig(defaults)))
            .isEqualTo(defaults);
    }

    @Test
    void set_bindsMachineTypeMapping() {
        ContainerConfig config = bind(Map.of(
            "orchard.nursery.container.machine-type-mapping.2.memory-mb", "2048"));

        assertThat(config.machineTypeMapping()).isEqualTo(Map.of(2, new ContainerConfig.MachineShape(2048)));
    }

    @Test
    void set_bindsBothProperties() {
        ContainerConfig config = bind(Map.of(
            "orchard.nursery.container.workspace-root", "/srv/plots",
            "orchard.nursery.container.engine-url", "tcp://engine:2375"));

        assertThat(config.workspaceRoot()).isEqualTo(Path.of("/srv/plots"));
        assertThat(config.engineUrl()).isEqualTo("tcp://engine:2375");
    }

    @Test
    void blankEngineUrl_meansTheEnvironmentsEngine() {
        assertThat(bind(Map.of("orchard.nursery.container.engine-url", "  ")).engineUrl()).isNull();
    }
}
