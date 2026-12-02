package dev.orchard.nursery.container;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ContainerConfigTest {

    private static ContainerConfig bind(Map<String, String> properties) {
        return new Binder(new MapConfigurationPropertySource(properties))
            .bindOrCreate("orchard.nursery.container", ContainerConfig.class);
    }

    @Test
    void unset_defaultsWorkspaceRootUnderUserHomeAndNoEngineUrl() {
        ContainerConfig config = bind(Map.of());

        assertThat(config.workspaceRoot()).isEqualTo(Path.of(System.getProperty("user.home"), ".orchard", "plots"));
        assertThat(config.engineUrl()).isNull();
        assertThat(config.machineTypeMapping()).isEqualTo(Map.of(
            2, new ContainerConfig.MachineShape(4096),
            4, new ContainerConfig.MachineShape(8192),
            8, new ContainerConfig.MachineShape(16384)));
        assertThat(config.machineType(3)).isEqualTo(new ContainerConfig.MachineShape(4096));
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
