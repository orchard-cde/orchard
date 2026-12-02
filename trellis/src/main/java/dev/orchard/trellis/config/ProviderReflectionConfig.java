package dev.orchard.trellis.config;

import dev.orchard.api.dto.ProviderInstanceRequest;
import dev.orchard.api.dto.ProviderInstanceResponse;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.nursery.aws.Ec2Config;
import dev.orchard.nursery.azure.AzureConfig;
import dev.orchard.nursery.container.ContainerConfig;
import dev.orchard.nursery.gcp.GoogleComputeConfig;
import dev.orchard.nursery.qemu.QemuConfig;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@RegisterReflectionForBinding({
    Ec2Config.class,
    Ec2Config.IpMode.class,
    QemuConfig.class,
    QemuConfig.MachineShape.class,
    ContainerConfig.class,
    ContainerConfig.MachineShape.class,
    GoogleComputeConfig.class,
    AzureConfig.class,
    ProviderInstance.class,
    ProviderInstanceRequest.class,
    ProviderInstanceResponse.class
})
public class ProviderReflectionConfig {
}
