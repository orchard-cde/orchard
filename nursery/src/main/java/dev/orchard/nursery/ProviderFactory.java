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
import dev.orchard.nursery.kubernetes.KubernetesConfig;
import dev.orchard.nursery.kubernetes.KubernetesGroveProvider;
import dev.orchard.nursery.qemu.QemuConfig;
import dev.orchard.nursery.qemu.QemuGroveProvider;
import dev.orchard.nursery.woodshed.WoodshedDefaults;
import dev.orchard.vine.ContainerCommandRunner;
import dev.orchard.vine.KubernetesClients;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.time.Duration;
import java.util.UUID;

public class ProviderFactory {

    private final FruitGrower fruitGrower;
    private final DevcontainerCliConfig devcontainerCliConfig;

    private final WoodshedDefaults woodshedDefaults;

    public ProviderFactory(FruitGrower fruitGrower, DevcontainerCliConfig devcontainerCliConfig,
                           WoodshedDefaults woodshedDefaults) {
        this.woodshedDefaults = woodshedDefaults;
        this.fruitGrower = fruitGrower;
        this.devcontainerCliConfig = devcontainerCliConfig;
    }

    public GroveProvider build(ProviderInstance instance) {
        ProviderConfiguration<?> bound = ProviderConfigurations.bind(instance.type(), instance.config());
        UUID id = instance.id();
        String name = instance.name();
        return switch (instance.type()) {
            case QEMU_LOCAL -> new QemuGroveProvider(id, name,
                ((QemuConfig) bound).withWoodshedDefaults(woodshedDefaults), devcontainerCliConfig, fruitGrower);
            case AWS_EC2 -> buildEc2(id, name, ((Ec2Config) bound).withWoodshedDefaults(woodshedDefaults));
            case GCP_COMPUTE -> new GoogleComputeGroveProvider(id, name, (GoogleComputeConfig) bound, fruitGrower);
            case AZURE_VM -> new AzureVmGroveProvider(id, name, (AzureConfig) bound, fruitGrower);
            case CONTAINER -> {
                ContainerConfig cfg = (ContainerConfig) bound;
                yield new ContainerGroveProvider(id, name, cfg, fruitGrower,
                    new ContainerCommandRunner(cfg.engineUrl()));
            }
            case KUBERNETES -> {
                KubernetesConfig cfg = ((KubernetesConfig) bound).withWoodshedDefaults(woodshedDefaults);
                yield new KubernetesGroveProvider(id, name, cfg, devcontainerCliConfig, fruitGrower,
                    KubernetesClients.create(cfg.kubeconfig()));
            }
        };
    }

    private Ec2GroveProvider buildEc2(UUID id, String name, Ec2Config cfg) {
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
        return new Ec2GroveProvider(id, name, cfg, operations, waiter, devcontainerCliConfig, fruitGrower);
    }
}
