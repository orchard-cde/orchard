package dev.orchard.trellis.config;

import dev.orchard.api.dto.ProviderInstanceRequest;
import dev.orchard.api.dto.ProviderInstanceResponse;
import dev.orchard.api.service.ProviderInstanceService;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.nursery.aws.Ec2Config;
import dev.orchard.nursery.azure.AzureConfig;
import dev.orchard.nursery.container.ContainerConfig;
import dev.orchard.nursery.gcp.GoogleComputeConfig;
import dev.orchard.nursery.qemu.QemuConfig;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderReflectionConfigTest {

    @Test
    void registersProviderConfigsAndInstanceTypes() {
        RuntimeHints hints = new RuntimeHints();
        new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, ProviderReflectionConfig.class);

        for (Class<?> type : new Class<?>[] {
                Ec2Config.class, Ec2Config.IpMode.class, QemuConfig.class, QemuConfig.MachineShape.class,
                ContainerConfig.class, ContainerConfig.MachineShape.class,
                GoogleComputeConfig.class, AzureConfig.class, ProviderInstance.class,
                ProviderInstanceRequest.class, ProviderInstanceResponse.class}) {
            assertThat(RuntimeHintsPredicates.reflection().onType(type)).as(type.getName()).accepts(hints);
        }
    }

    @Test
    void doesNotRegisterUnrelatedTypes() {
        RuntimeHints hints = new RuntimeHints();
        new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, ProviderReflectionConfig.class);

        assertThat(RuntimeHintsPredicates.reflection().onType(ProviderInstanceService.class)).rejects(hints);
    }
}
