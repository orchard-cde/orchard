package org.orchard.nursery;

import org.orchard.core.model.ProviderInstance;
import org.orchard.nursery.aws.DefaultEc2Operations;
import org.orchard.nursery.aws.Ec2Config;
import org.orchard.nursery.aws.Ec2GroveProvider;
import org.orchard.nursery.aws.Ec2InstanceWaiter;
import org.orchard.nursery.azure.AzureConfig;
import org.orchard.nursery.azure.AzureVmGroveProvider;
import org.orchard.nursery.container.ContainerConfig;
import org.orchard.nursery.container.ContainerGroveProvider;
import org.orchard.nursery.gcp.GoogleComputeConfig;
import org.orchard.nursery.gcp.GoogleComputeGroveProvider;
import org.orchard.nursery.kubernetes.KubernetesConfig;
import org.orchard.nursery.kubernetes.KubernetesGroveProvider;
import org.orchard.nursery.qemu.QemuConfig;
import org.orchard.nursery.qemu.QemuGroveProvider;
import org.orchard.nursery.woodshed.WoodshedSettings;
import org.orchard.vine.ContainerCommandRunner;
import org.orchard.vine.KubernetesClients;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.time.Duration;
import java.util.UUID;

public class ProviderFactory {

    private final FruitGrower fruitGrower;
    private final DevcontainerCliConfig devcontainerCliConfig;
    private final WoodshedSettings woodshed;

    private final boolean acornEnabled;

    public ProviderFactory(FruitGrower fruitGrower, DevcontainerCliConfig devcontainerCliConfig,
                           WoodshedSettings woodshed) {
        this(fruitGrower, devcontainerCliConfig, woodshed, false);
    }

    public ProviderFactory(FruitGrower fruitGrower, DevcontainerCliConfig devcontainerCliConfig,
                           WoodshedSettings woodshed, boolean acornEnabled) {
        this.woodshed = woodshed;
        this.acornEnabled = acornEnabled;
        this.fruitGrower = fruitGrower;
        this.devcontainerCliConfig = devcontainerCliConfig;
    }

    public GroveProvider build(ProviderInstance instance) {
        ProviderConfiguration<?> bound = ProviderConfigurations.bind(instance.type(), instance.config());
        UUID id = instance.id();
        String name = instance.name();
        return switch (instance.type()) {
            case QEMU_LOCAL -> new QemuGroveProvider(id, name,
                (QemuConfig) bound, devcontainerCliConfig, fruitGrower, woodshed);
            case AWS_EC2 -> buildEc2(id, name, (Ec2Config) bound);
            case GCP_COMPUTE -> new GoogleComputeGroveProvider(id, name, (GoogleComputeConfig) bound, fruitGrower);
            case AZURE_VM -> new AzureVmGroveProvider(id, name, (AzureConfig) bound, fruitGrower);
            case CONTAINER -> {
                ContainerConfig cfg = (ContainerConfig) bound;
                yield new ContainerGroveProvider(id, name, cfg, fruitGrower,
                    new ContainerCommandRunner(cfg.engineUrl()), acornEnabled);
            }
            case KUBERNETES -> {
                KubernetesConfig cfg = (KubernetesConfig) bound;
                yield new KubernetesGroveProvider(id, name, cfg, devcontainerCliConfig, fruitGrower,
                    KubernetesClients.create(cfg.kubeconfig()), woodshed);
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
        return new Ec2GroveProvider(id, name, cfg, operations, waiter, devcontainerCliConfig, fruitGrower, woodshed);
    }
}
