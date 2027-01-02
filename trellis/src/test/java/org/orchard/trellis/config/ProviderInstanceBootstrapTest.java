package org.orchard.trellis.config;

import org.orchard.api.service.AcornProperties;
import org.orchard.core.model.ProviderInstance;
import org.orchard.core.model.ProviderType;
import org.orchard.nursery.ProviderConfigurations;
import org.orchard.nursery.ProviderInstanceRegistry;
import org.orchard.nursery.container.ContainerConfig;
import org.orchard.nursery.qemu.QemuConfig;
import org.orchard.roots.entity.ProviderInstanceEntity;
import org.orchard.roots.repository.ProviderInstanceRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class ProviderInstanceBootstrapTest {

    private final ProviderInstanceRepository repository = mock(ProviderInstanceRepository.class);
    private final ProviderInstanceRegistry registry = mock(ProviderInstanceRegistry.class);
    private final AcornProperties acorn = new AcornProperties();
    private final ProviderInstanceBootstrap bootstrap = new ProviderInstanceBootstrap(repository, registry, acorn);

    private static final String ACORN_OFF = "container groves have no shell or exec until acorn is enabled";

    private void rows(ProviderType type) {
        ProviderInstance instance = ProviderInstance.create("a", type,
            ProviderConfigurations.toConfig(type == ProviderType.CONTAINER
                ? ContainerConfig.defaults() : QemuConfig.platformDefaults())).withDefault(true);
        when(repository.count()).thenReturn(1L);
        when(repository.findAll()).thenReturn(List.of(ProviderInstanceEntity.fromModel(instance)));
    }

    @Test
    void containerInstanceWithAcornOff_warns(CapturedOutput output) {
        acorn.setEnabled(false);
        rows(ProviderType.CONTAINER);

        bootstrap.run(new DefaultApplicationArguments());

        assertThat(output).contains("WARN").contains(ACORN_OFF).contains("ORCHARD_ACORN_ENABLED");
    }

    @Test
    void containerInstanceWithAcornOn_doesNotWarn(CapturedOutput output) {
        rows(ProviderType.CONTAINER);

        bootstrap.run(new DefaultApplicationArguments());

        assertThat(output).doesNotContain(ACORN_OFF);
    }

    @Test
    void noContainerInstanceWithAcornOff_doesNotWarn(CapturedOutput output) {
        acorn.setEnabled(false);
        rows(ProviderType.QEMU_LOCAL);

        bootstrap.run(new DefaultApplicationArguments());

        assertThat(output).doesNotContain(ACORN_OFF);
    }

    @Test
    void emptyTable_seedsQemuLocalAsDefaultAndContainer_thenLoadsBoth() {
        List<ProviderInstanceEntity> saved = new ArrayList<>();
        when(repository.count()).thenReturn(0L);
        when(repository.save(any())).thenAnswer(inv -> {
            saved.add(inv.getArgument(0));
            return inv.getArgument(0);
        });
        when(repository.findAll()).thenAnswer(inv -> List.copyOf(saved));

        bootstrap.run(new DefaultApplicationArguments());

        ArgumentCaptor<ProviderInstanceEntity> captor = ArgumentCaptor.forClass(ProviderInstanceEntity.class);
        verify(repository, times(2)).save(captor.capture());
        Map<String, ProviderInstance> byName = new java.util.HashMap<>();
        captor.getAllValues().forEach(e -> byName.put(e.getName(), e.toModel()));
        assertThat(byName).containsOnlyKeys("qemu-local", "container");

        ProviderInstance qemu = byName.get("qemu-local");
        assertThat(qemu.type()).isEqualTo(ProviderType.QEMU_LOCAL);
        assertThat(qemu.isDefault()).isTrue();
        assertThat(qemu.config()).isEqualTo(ProviderConfigurations.toConfig(QemuConfig.platformDefaults()));
        assertThat(qemu.config()).doesNotContainKeys("woodshedUrl", "woodshedRegistries");

        ProviderInstance container = byName.get("container");
        assertThat(container.type()).isEqualTo(ProviderType.CONTAINER);
        assertThat(container.isDefault()).isFalse();
        assertThat(container.config()).isEqualTo(ProviderConfigurations.toConfig(ContainerConfig.defaults()));

        ArgumentCaptor<ProviderInstance> put = ArgumentCaptor.forClass(ProviderInstance.class);
        verify(registry, times(2)).put(put.capture());
        assertThat(put.getAllValues()).extracting(ProviderInstance::name)
            .containsExactlyInAnyOrder("qemu-local", "container");
    }

    @Test
    void populatedTable_seedsNothingAndLoadsEveryRow(CapturedOutput output) {
        ProviderInstance a = ProviderInstance.create("a", ProviderType.CONTAINER,
            ProviderConfigurations.toConfig(ContainerConfig.defaults())).withDefault(true);
        ProviderInstance b = ProviderInstance.create("b", ProviderType.CONTAINER,
            ProviderConfigurations.toConfig(ContainerConfig.defaults()));
        when(repository.count()).thenReturn(2L);
        when(repository.findAll()).thenReturn(List.of(
            ProviderInstanceEntity.fromModel(a), ProviderInstanceEntity.fromModel(b)));

        bootstrap.run(new DefaultApplicationArguments());

        verify(repository, never()).save(any());
        ArgumentCaptor<ProviderInstance> put = ArgumentCaptor.forClass(ProviderInstance.class);
        verify(registry, times(2)).put(put.capture());
        assertThat(put.getAllValues()).extracting(ProviderInstance::id).containsExactly(a.id(), b.id());
        assertThat(output).doesNotContain("No default provider instance");
    }

    @Test
    void noDefaultAmongRows_logsAWarningAndStillLoads(CapturedOutput output) {
        ProviderInstance a = ProviderInstance.create("a", ProviderType.CONTAINER,
            ProviderConfigurations.toConfig(ContainerConfig.defaults()));
        when(repository.count()).thenReturn(1L);
        when(repository.findAll()).thenReturn(List.of(ProviderInstanceEntity.fromModel(a)));

        bootstrap.run(new DefaultApplicationArguments());

        verify(registry).put(any());
        assertThat(output).contains("WARN").contains("No default provider instance");
    }

    @Test
    void runsBeforeEveryOtherRunner() {
        assertThat(ProviderInstanceBootstrap.class.getAnnotation(Order.class).value())
            .isEqualTo(Ordered.HIGHEST_PRECEDENCE);
    }
}
