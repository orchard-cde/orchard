package dev.orchard.nursery;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.nursery.aws.DefaultEc2Operations;
import dev.orchard.nursery.aws.Ec2Config;
import dev.orchard.nursery.aws.Ec2GroveProvider;
import dev.orchard.nursery.aws.Ec2InstanceWaiter;
import dev.orchard.nursery.azure.AzureConfig;
import dev.orchard.nursery.azure.AzureVmGroveProvider;
import dev.orchard.nursery.container.ContainerConfig;
import dev.orchard.nursery.container.ContainerGroveProvider;
import dev.orchard.nursery.gcp.GoogleComputeConfig;
import dev.orchard.nursery.gcp.GoogleComputeGroveProvider;
import dev.orchard.nursery.qemu.QemuConfig;
import dev.orchard.nursery.qemu.QemuGroveProvider;
import dev.orchard.vine.ContainerCommandRunner;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.time.Duration;

public class ProviderFactory {

    private final FruitGrower fruitGrower;
    private final DevcontainerCliConfig devcontainerCliConfig;

    public ProviderFactory(FruitGrower fruitGrower, DevcontainerCliConfig devcontainerCliConfig) {
        this.fruitGrower = fruitGrower;
        this.devcontainerCliConfig = devcontainerCliConfig;
    }

    public GroveProvider build(ProviderInstance instance) {
        ProviderConfiguration<?> bound = ProviderConfigurations.bind(instance.type(), instance.config());
        return switch (instance.type()) {
            case QEMU_LOCAL -> new QemuGroveProvider((QemuConfig) bound, devcontainerCliConfig, fruitGrower);
            case AWS_EC2 -> buildEc2((Ec2Config) bound);
            case GCP_COMPUTE -> new GoogleComputeGroveProvider((GoogleComputeConfig) bound, fruitGrower);
            case AZURE_VM -> new AzureVmGroveProvider((AzureConfig) bound, fruitGrower);
            case CONTAINER -> {
                ContainerConfig cfg = (ContainerConfig) bound;
                yield new ContainerGroveProvider(cfg, fruitGrower, new ContainerCommandRunner(cfg.engineUrl()));
            }
        };
    }

    private Ec2GroveProvider buildEc2(Ec2Config cfg) {
        Ec2Client client = Ec2Client.builder()
            .region(Region.of(cfg.region()))
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();
        DefaultEc2Operations operations = new DefaultEc2Operations(client);
        Ec2InstanceWaiter waiter = new Ec2InstanceWaiter(
            operations,
            Duration.ofMinutes(3),
            Duration.ofSeconds(5),
            Duration.ofMinutes(3),
            Duration.ofSeconds(5),
            Ec2InstanceWaiter.shellSshProbe(cfg.sshKeyPath())
        );
        return new Ec2GroveProvider(cfg, operations, waiter, devcontainerCliConfig, fruitGrower);
    }
}
