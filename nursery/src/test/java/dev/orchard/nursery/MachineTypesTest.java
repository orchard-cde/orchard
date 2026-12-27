package dev.orchard.nursery;

import dev.orchard.nursery.aws.Ec2Config;
import dev.orchard.nursery.azure.AzureConfig;
import dev.orchard.nursery.gcp.GoogleComputeConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class MachineTypesTest {

    static Stream<Arguments> records() {
        Function<Map<Integer, String>, MachineTypes<String>> ec2 = mapping -> new Ec2Config(
            "us-east-1", "ami-test", "orchard-key", "sg-test", "subnet-test",
            mapping, Ec2Config.IpMode.AUTO, Path.of("/tmp/orchard-key"), null, null);
        Function<Map<Integer, String>, MachineTypes<String>> gcp = mapping -> new GoogleComputeConfig(
            "orchard-project", "us-central1-a", mapping, "ubuntu-2204-lts", "ubuntu-os-cloud");
        Function<Map<Integer, String>, MachineTypes<String>> azure = mapping -> new AzureConfig(
            "sub", "rg", "eastus", mapping);
        return Stream.of(
            Arguments.of("aws-ec2", ec2, "t3.xlarge", "t3.small"),
            Arguments.of("gcp-compute", gcp, "e2-standard-4", "e2-standard-2"),
            Arguments.of("azure-vm", azure, "Standard_D4s_v5", "Standard_B2s"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("records")
    void machineType_usesMappingThenDefault(String type, Function<Map<Integer, String>, MachineTypes<String>> config,
                                            String mapped, String fallback) {
        MachineTypes<String> types = config.apply(Map.of(4, mapped));

        assertThat(types.machineType(4)).isEqualTo(mapped);
        assertThat(types.machineType(99)).isEqualTo(fallback);
    }
}
