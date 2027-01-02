package org.orchard.nursery.aws;

import org.orchard.nursery.woodshed.WoodshedSettings;
import org.orchard.core.model.Plot;
import org.orchard.core.model.ProviderType;
import org.orchard.core.model.PlotState;
import org.orchard.core.model.VmEndpoint;
import org.orchard.core.model.Host;
import org.orchard.core.model.ProviderHandle;
import org.orchard.core.model.VmPlot;
import org.orchard.nursery.AbstractVmGroveProvider;
import org.orchard.nursery.DevcontainerCliConfig;
import org.orchard.nursery.FruitGrower;
import org.orchard.nursery.GroveProvider;
import org.orchard.nursery.aws.Ec2Operations.InstanceDescription;
import org.orchard.nursery.aws.Ec2Operations.InstanceNotFoundException;
import org.orchard.nursery.aws.Ec2Operations.RunInstanceParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;

/**
 * AWS EC2 implementation of {@link GroveProvider}.
 *
 * <p>Provisions EC2 instances using cloud-init for initial bootstrap. Each method
 * runs on a virtual-thread executor matching {@code QemuGroveProvider}'s pattern.
 *
 * <p><b>Failure semantics:</b> on any exception during {@link #plantSubstrate(Plot)},
 * the plot moves to {@link PlotState#BLIGHTED} and the instance is
 * <i>not</i> terminated (matches QEMU's leak-and-return-BLIGHTED behavior;
 * operators are expected to clean up via the AWS console).
 */
public class Ec2GroveProvider extends AbstractVmGroveProvider<String> {

    private static final Logger log = LoggerFactory.getLogger(Ec2GroveProvider.class);
    private static final int SSH_PORT = 22;
    private static final Duration DRAIN_LIMIT = Duration.ofMinutes(10);

    private final Ec2Config config;
    private final Ec2Operations operations;
    private final Ec2InstanceWaiter waiter;
    private final DevcontainerCliConfig devcontainerCliConfig;
    private final WoodshedSettings woodshed;

    public Ec2GroveProvider(UUID id, String name, Ec2Config config, Ec2Operations operations,
                            Ec2InstanceWaiter waiter, DevcontainerCliConfig devcontainerCliConfig,
                            FruitGrower fruitGrower, WoodshedSettings woodshed) {
        super(id, name, Executors.newVirtualThreadPerTaskExecutor(), fruitGrower);
        this.config = config;
        this.operations = operations;
        this.waiter = waiter;
        this.devcontainerCliConfig = devcontainerCliConfig;
        this.woodshed = woodshed;
    }

    WoodshedSettings woodshed() {
        return woodshed;
    }

    @Override
    protected Path vmSshKeyPath() {
        return config.sshKeyPath();
    }

    @Override
    public ProviderType type() {
        return ProviderType.AWS_EC2;
    }

    @Override
    protected String launch(VmPlot plot) {
        String publicKey = readPublicKey();

        String userDataBase64 = Ec2UserData.encode(Ec2UserData.render(
            publicKey, plot.authorizedKeys(), devcontainerCliConfig.version(),
            woodshed.url(), woodshed.registriesOrDefault()));
        String instanceType = config.machineType(plot.spec().cpuCores());

        Map<String, String> tags = Map.of(
            "Name", "orchard-" + plot.id(),
            "orchard:grove-id", plot.groveId().toString(),
            "orchard:seedling-id", plot.id().toString()
        );

        RunInstanceParams params = new RunInstanceParams(
            config.amiId(), instanceType, config.keyPairName(),
            config.securityGroupId(), config.subnetId(), userDataBase64,
            plot.spec().diskGb(), tags);

        String instanceId = operations.runInstance(params);
        log.info("Launched EC2 instance {} for plot {}", instanceId, plot.id());
        return instanceId;
    }

    @Override
    protected void awaitRunning(VmPlot plot, String instanceId) {
        waiter.awaitRunning(instanceId);
    }

    @Override
    protected VmEndpoint resolveEndpoint(VmPlot plot, String instanceId) {
        InstanceDescription desc = operations.describeInstance(instanceId);
        return new VmEndpoint(new ProviderHandle(instanceId), new Host(selectIp(desc)), SSH_PORT);
    }

    @Override
    protected void awaitReachable(VmPlot plot, VmEndpoint endpoint) {
        waiter.awaitSshReady(endpoint.host().value(), endpoint.sshPort());
    }

    @Override
    protected String failureContext(String instanceId) {
        return instanceId == null ? "" : " (instance=" + instanceId + ")";
    }

    @Override
    public CompletableFuture<Plot> water(Plot plot) {
        VmPlot vm = narrow(plot);
        return CompletableFuture.supplyAsync(() -> {
            String instanceId = vm.providerHandle();
            operations.startInstance(instanceId);
            waiter.awaitRunning(instanceId);
            InstanceDescription desc = operations.describeInstance(instanceId);
            String host = selectIp(desc);
            waiter.awaitSshReady(host, vm.sshPort());
            return vm.withEndpoint(new VmEndpoint(new ProviderHandle(instanceId), new Host(host), vm.sshPort()))
                .withState(PlotState.ROOTED);
        }, executor);
    }

    @Override
    public CompletableFuture<Plot> dormant(Plot plot) {
        VmPlot vm = narrow(plot);
        return CompletableFuture.supplyAsync(() -> {
            operations.stopInstance(vm.providerHandle());
            waiter.awaitStopped(vm.providerHandle());
            return vm.withState(PlotState.DORMANT);
        }, executor);
    }

    @Override
    public CompletableFuture<Void> uproot(Plot plot) {
        VmPlot vm = narrow(plot);
        return CompletableFuture.supplyAsync(() -> {
            try {
                operations.terminateInstance(vm.providerHandle());
                log.info("Uprooted plot {} (instance={})",
                    vm.id(), vm.providerHandle());
            } catch (Exception e) {
                log.error("Failed to uproot plot {} (instance={}): {}",
                    vm.id(), vm.providerHandle(), e.getMessage(), e);
                throw new CompletionException(e);
            }
            return (Void) null;
        }, executor);
    }

    @Override
    public CompletableFuture<Plot> inspect(Plot plot) {
        VmPlot vm = narrow(plot);
        return CompletableFuture.supplyAsync(() -> {
            try {
                InstanceDescription desc = operations.describeInstance(vm.providerHandle());
                PlotState mapped = switch (desc.state()) {
                    case RUNNING -> PlotState.ROOTED;
                    case STOPPING, SHUTTING_DOWN -> PlotState.WILTING;
                    case STOPPED -> PlotState.DORMANT;
                    case TERMINATED -> PlotState.WITHERED;
                    case PENDING -> PlotState.SPROUTING;
                    case UNKNOWN -> vm.state();
                };
                return vm.withState(mapped);
            } catch (InstanceNotFoundException e) {
                return vm.withState(PlotState.WITHERED);
            } catch (Exception e) {
                log.warn("Failed to inspect plot {} (instance={}): {}",
                    vm.id(), vm.providerHandle(), e.getMessage());
                return vm;
            }
        }, executor);
    }

    @Override
    public boolean isAvailable() {
        if (isBlank(config.region()) || isBlank(config.amiId())
            || isBlank(config.keyPairName()) || isBlank(config.securityGroupId())
            || isBlank(config.subnetId())) {
            log.warn("AWS EC2 provider unavailable: required config field is blank");
            return false;
        }
        if (config.sshKeyPath() == null) {
            log.warn("AWS EC2 provider unavailable: sshKeyPath is null");
            return false;
        }
        Path publicKeyPath = config.publicKeyPath();
        if (!Files.isReadable(publicKeyPath)) {
            log.warn("AWS EC2 provider unavailable: public key not readable at {}", publicKeyPath);
            return false;
        }
        if (!operations.canReachApi()) {
            log.warn("AWS EC2 provider unavailable: EC2 API unreachable in region {}", config.region());
            return false;
        }
        return true;
    }

    /**
     * Stops the executor accepting work and closes the operations client when it is closeable,
     * once in-flight work finishes or ten minutes pass. Called by Spring at shutdown and by
     * {@link org.orchard.nursery.ProviderInstanceRegistry} when an instance is replaced or removed.
     */
    @Override
    public void close() {
        log.info("Shutting down EC2 seedling provider executor");
        closeAfterDrain(operations instanceof AutoCloseable closeable ? closeable : null, DRAIN_LIMIT);
    }

    private String readPublicKey() {
        try {
            return Files.readString(config.publicKeyPath()).trim();
        } catch (Exception e) {
            throw new IllegalStateException(
                "Failed to read SSH public key at " + config.publicKeyPath(), e);
        }
    }

    private String selectIp(InstanceDescription desc) {
        return switch (config.ipMode()) {
            case AUTO -> desc.publicIp() != null ? desc.publicIp() : requirePrivate(desc);
            case PUBLIC -> requirePublic(desc);
            case PRIVATE -> requirePrivate(desc);
        };
    }

    private static String requirePublic(InstanceDescription desc) {
        if (desc.publicIp() == null) {
            throw new IllegalStateException(
                "ipMode=PUBLIC but instance " + desc.instanceId() + " has no public IP");
        }
        return desc.publicIp();
    }

    private static String requirePrivate(InstanceDescription desc) {
        if (desc.privateIp() == null) {
            throw new IllegalStateException(
                "Instance " + desc.instanceId() + " has no private IP");
        }
        return desc.privateIp();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
