package org.orchard.e2e;

import org.orchard.nursery.woodshed.WoodshedSettings;
import org.orchard.core.model.Plot;
import org.orchard.core.model.SeedlingSpec;
import org.orchard.core.model.VmSpec;
import org.orchard.core.model.PlotState;
import org.orchard.nursery.DevcontainerCliConfig;
import org.orchard.nursery.FruitGrower;
import org.orchard.nursery.aws.DefaultEc2Operations;
import org.orchard.nursery.aws.Ec2Config;
import org.orchard.nursery.aws.Ec2GroveProvider;
import org.orchard.nursery.aws.Ec2InstanceWaiter;
import org.orchard.nursery.aws.Ec2Operations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateSecurityGroupRequest;
import software.amazon.awssdk.services.ec2.model.CreateSubnetRequest;
import software.amazon.awssdk.services.ec2.model.CreateVpcRequest;
import software.amazon.awssdk.services.ec2.model.DescribeImagesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeVolumesRequest;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.Volume;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@ExtendWith(LocalStackPrerequisiteExtension.class)
class Ec2ProviderIntegrationTest {

    @Container
    static LocalStackContainer localstack =
        new LocalStackContainer(DockerImageName.parse("localstack/localstack:3.8.0"))
            .withServices("ec2");

    @TempDir
    static Path tempDir;

    // class-scoped resources — created once in @BeforeAll, torn down in @AfterAll
    private static Ec2Client rawClient;
    private static Ec2Operations ops;
    private static Ec2GroveProvider provider;
    private static String securityGroupId;
    private static String subnetId;
    private static String amiId;

    @BeforeAll
    static void setUpAll() throws Exception {
        Path keyPath = tempDir.resolve("orchard_int_ed25519");
        Files.writeString(keyPath, "private-fake");
        Files.writeString(Path.of(keyPath + ".pub"), "ssh-ed25519 AAAA testkey orchard@int");

        rawClient = Ec2Client.builder()
            .endpointOverride(localstack.getEndpoint())
            .credentialsProvider(StaticCredentialsProvider.create(
                AwsBasicCredentials.create(localstack.getAccessKey(), localstack.getSecretKey())))
            .region(Region.of(localstack.getRegion()))
            .httpClient(UrlConnectionHttpClient.create())
            .build();

        // LocalStack 3 validates that the security group and subnet actually exist before
        // accepting RunInstances, so we must create them up front.
        String vpcId = rawClient.createVpc(CreateVpcRequest.builder()
            .cidrBlock("10.0.0.0/16").build())
            .vpc().vpcId();

        subnetId = rawClient.createSubnet(CreateSubnetRequest.builder()
            .vpcId(vpcId).cidrBlock("10.0.1.0/24").build())
            .subnet().subnetId();

        securityGroupId = rawClient.createSecurityGroup(CreateSecurityGroupRequest.builder()
            .groupName("orchard-int-test")
            .description("Integration test security group")
            .vpcId(vpcId).build())
            .groupId();

        amiId = rawClient.describeImages(DescribeImagesRequest.builder().build()).images().stream()
            .filter(image -> image.rootDeviceName() != null)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("LocalStack lists no AMI with a root device name"))
            .imageId();

        ops = new DefaultEc2Operations(rawClient);

        // No-op SSH probe — LocalStack doesn't actually run cloud-init or sshd.
        Ec2InstanceWaiter waiter = new Ec2InstanceWaiter(
            ops,
            Duration.ofSeconds(30), Duration.ofMillis(200),
            Duration.ofSeconds(2),  Duration.ofMillis(100),
            (host, port) -> true);

        Ec2Config config = new Ec2Config(
            localstack.getRegion(),
            amiId,
            "orchard-key",
            securityGroupId,
            subnetId,
            Map.of(2, "t3.small"),
            Ec2Config.IpMode.AUTO,
            keyPath
        );

        provider = new Ec2GroveProvider(UUID.randomUUID(), "test", config, ops, waiter,
            new DevcontainerCliConfig("0.87.0", 0, 0), new FruitGrower(), new WoodshedSettings(null, null, null, null));
    }

    @AfterAll
    static void tearDownAll() {
        if (provider != null) {
            provider.close();
        }
        if (rawClient != null) {
            rawClient.close();
        }
    }

    @Test
    void provider_plantSubstrate_completesWithoutUnhandledExceptionAgainstLocalStack() {
        Plot germinated = provider.reserve(UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));

        // LocalStack does not bind a real socket on the instance's IP, so the SSH wait
        // (phase 1: TCP port) will time out. plant() handles that by returning BLIGHTED.
        // ROOTED is acceptable if LocalStack happens to expose a reachable port; either
        // outcome means the provider survived the full call-chain without throwing.
        Plot planted = provider.plantSubstrate(germinated).join();

        assertThat(planted.state()).isIn(PlotState.ROOTED, PlotState.BLIGHTED);

        List<String> instanceIds = rawClient.describeInstances(DescribeInstancesRequest.builder()
                .filters(Filter.builder().name("tag:orchard:seedling-id").values(germinated.id().toString()).build())
                .build()).reservations().stream()
            .flatMap(r -> r.instances().stream())
            .map(Instance::instanceId)
            .toList();
        assertThat(instanceIds).hasSize(1);

        assertThat(rawClient.describeVolumes(DescribeVolumesRequest.builder()
                .filters(Filter.builder().name("attachment.instance-id").values(instanceIds.get(0)).build())
                .build()).volumes())
            .extracting(Volume::size)
            .containsExactly(SeedlingSpec.from(VmSpec.small()).diskGb());
    }

    @Test
    void operations_runDescribeTerminate_roundTripsViaLocalStack() {
        // Verify the SDK serialization surface end-to-end: launch, describe, terminate.
        String instanceId = ops.runInstance(new Ec2Operations.RunInstanceParams(
            amiId, "t3.small", "k", securityGroupId, subnetId, "BASE64", 40,
            Map.of("Name", "direct-test")));

        assertThat(instanceId).startsWith("i-");

        assertThat(rawClient.describeVolumes(DescribeVolumesRequest.builder()
                .filters(Filter.builder().name("attachment.instance-id").values(instanceId).build())
                .build()).volumes())
            .extracting(Volume::size)
            .containsExactly(40);

        Ec2Operations.InstanceDescription desc = ops.describeInstance(instanceId);
        assertThat(desc.instanceId()).isEqualTo(instanceId);
        assertThat(desc.state()).isIn(
            Ec2Operations.AwsInstanceState.RUNNING,
            Ec2Operations.AwsInstanceState.PENDING);

        ops.terminateInstance(instanceId);

        // LocalStack still reports the terminated instance for a window; describe should
        // either return TERMINATED/SHUTTING_DOWN or eventually throw NotFound.
        try {
            Ec2Operations.InstanceDescription after = ops.describeInstance(instanceId);
            assertThat(after.state()).isIn(
                Ec2Operations.AwsInstanceState.TERMINATED,
                Ec2Operations.AwsInstanceState.SHUTTING_DOWN);
        } catch (Ec2Operations.InstanceNotFoundException expected) {
        }
    }

    @Test
    void operations_terminateMissingInstance_isSilentlyOk() {
        // Idempotency check — uprooting an already-gone instance must not throw.
        ops.terminateInstance("i-doesnotexist0");
    }
}
