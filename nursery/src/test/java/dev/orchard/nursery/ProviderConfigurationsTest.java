package dev.orchard.nursery;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.aws.Ec2Config;
import dev.orchard.nursery.azure.AzureConfig;
import dev.orchard.nursery.container.ContainerConfig;
import dev.orchard.nursery.gcp.GoogleComputeConfig;
import dev.orchard.nursery.kubernetes.KubernetesConfig;
import dev.orchard.nursery.qemu.QemuConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderConfigurationsTest {

    /** Added after rows were already stored, so a row without them must still bind. */
    private static final Set<String> OPTIONAL_WOODSHED_KEYS = Set.of("woodshedUrl", "woodshedRegistries");

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void bind_eachType_fullMap_bindsRecord(ProviderType type) {
        ProviderConfiguration<?> bound = ProviderConfigurations.bind(type, TestProviderConfigs.full(type));

        assertThat(bound).isInstanceOf(ProviderConfigurations.configClass(type));
        switch (type) {
            case AWS_EC2 -> assertThat(((Ec2Config) bound).region()).isEqualTo("us-east-1");
            case QEMU_LOCAL -> assertThat(((QemuConfig) bound).qemuBinary()).isEqualTo(Path.of("/usr/bin/qemu-system-x86_64"));
            case CONTAINER -> assertThat(((ContainerConfig) bound).workspaceRoot()).isEqualTo(Path.of("/var/lib/orchard/plots"));
            case GCP_COMPUTE -> assertThat(((GoogleComputeConfig) bound).project()).isEqualTo("orchard-project");
            case AZURE_VM -> assertThat(((AzureConfig) bound).subscriptionId()).isEqualTo("00000000-0000-0000-0000-000000000000");
            case KUBERNETES -> assertThat(((KubernetesConfig) bound).namespace()).isEqualTo("orchard-groves");
        }
    }

    @Test
    void bind_ec2_nestedMapBindsToIntegerKeys() {
        Ec2Config config = (Ec2Config) ProviderConfigurations.bind(ProviderType.AWS_EC2,
            TestProviderConfigs.full(ProviderType.AWS_EC2));

        assertThat(config.machineTypeMapping().get(2)).isEqualTo("t3.small");
    }

    @Test
    void bind_ec2_ipModeBindsEnum() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.AWS_EC2);
        map.put("ipMode", "PRIVATE");

        Ec2Config config = (Ec2Config) ProviderConfigurations.bind(ProviderType.AWS_EC2, map);

        assertThat(config.ipMode()).isEqualTo(Ec2Config.IpMode.PRIVATE);
    }

    @Test
    void bind_expandsLeadingTildeInPathValues() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.AWS_EC2);
        map.put("sshKeyPath", "~/.orchard/keys/k");

        Ec2Config config = (Ec2Config) ProviderConfigurations.bind(ProviderType.AWS_EC2, map);

        assertThat(config.sshKeyPath()).isEqualTo(Path.of(System.getProperty("user.home"), ".orchard/keys/k"));
        assertThat(map.get("sshKeyPath")).isEqualTo("~/.orchard/keys/k");
    }

    @Test
    void bind_leavesOtherTildesAlone() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.AWS_EC2);
        map.put("keyPairName", "a~b");
        map.put("sshKeyPath", "/keys/a~b");

        Ec2Config config = (Ec2Config) ProviderConfigurations.bind(ProviderType.AWS_EC2, map);

        assertThat(config.keyPairName()).isEqualTo("a~b");
        assertThat(config.sshKeyPath()).isEqualTo(Path.of("/keys/a~b"));
    }

    @Test
    void bind_ec2_pathFromString() {
        Ec2Config config = (Ec2Config) ProviderConfigurations.bind(ProviderType.AWS_EC2,
            TestProviderConfigs.full(ProviderType.AWS_EC2));

        assertThat(config.sshKeyPath()).isEqualTo(Path.of("/home/orchard/.ssh/orchard"));
    }

    @Test
    void bind_qemu_stringIntAndBoolean() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        map.put("enableKvm", "true");

        QemuConfig config = (QemuConfig) ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, map);

        assertThat(config.sshPortRangeStart()).isEqualTo(49152);
        assertThat(config.enableKvm()).isTrue();
    }

    @Test
    void bind_qemu_machineTypeMappingBindsNestedShapes() {
        QemuConfig config = (QemuConfig) ProviderConfigurations.bind(ProviderType.QEMU_LOCAL,
            TestProviderConfigs.full(ProviderType.QEMU_LOCAL));

        assertThat(config.machineTypeMapping().get(4)).isEqualTo(new QemuConfig.MachineShape(8192, 100));
    }

    @Test
    void bind_container_machineTypeMappingBindsNestedShapes() {
        ContainerConfig config = (ContainerConfig) ProviderConfigurations.bind(ProviderType.CONTAINER,
            TestProviderConfigs.full(ProviderType.CONTAINER));

        assertThat(config.machineTypeMapping())
            .containsExactlyInAnyOrderEntriesOf(Map.of(
                2, new ContainerConfig.MachineShape(4096), 4, new ContainerConfig.MachineShape(8192)));
    }

    @Test
    void bind_nullMachineTypeMapping_qemuAndContainerUseTheirDefaults() {
        Map<String, Object> qemu = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        qemu.put("machineTypeMapping", null);
        Map<String, Object> container = TestProviderConfigs.full(ProviderType.CONTAINER);
        container.put("machineTypeMapping", null);

        assertThat(((QemuConfig) ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, qemu)).machineTypeMapping())
            .isEqualTo(QemuConfig.platformDefaults().machineTypeMapping());
        assertThat(((ContainerConfig) ProviderConfigurations.bind(ProviderType.CONTAINER, container)).machineTypeMapping())
            .isEqualTo(new ContainerConfig(null, null, null).machineTypeMapping());
    }

    @Test
    void bind_nullMachineTypeMapping_cloudTypesUseTheirDefaults() {
        Map<String, Object> ec2 = TestProviderConfigs.full(ProviderType.AWS_EC2);
        ec2.put("machineTypeMapping", null);
        Map<String, Object> gcp = TestProviderConfigs.full(ProviderType.GCP_COMPUTE);
        gcp.put("machineTypeMapping", null);
        Map<String, Object> azure = TestProviderConfigs.full(ProviderType.AZURE_VM);
        azure.put("machineTypeMapping", null);

        assertThat(((Ec2Config) ProviderConfigurations.bind(ProviderType.AWS_EC2, ec2)).machineTypeMapping())
            .isEqualTo(Map.of(2, "t3.small", 4, "t3.medium", 8, "t3.xlarge"));
        assertThat(((GoogleComputeConfig) ProviderConfigurations.bind(ProviderType.GCP_COMPUTE, gcp)).machineTypeMapping())
            .isEqualTo(Map.of(2, "e2-standard-2", 4, "e2-standard-4", 8, "e2-standard-8"));
        assertThat(((AzureConfig) ProviderConfigurations.bind(ProviderType.AZURE_VM, azure)).machineTypeMapping())
            .isEqualTo(Map.of(2, "Standard_B2s", 4, "Standard_B4ms", 8, "Standard_D8s_v3"));
    }

    @Test
    void bind_nestedShapeMissingField_rejectedNamingItsPath() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        map.put("machineTypeMapping", Map.of("2", Map.of("memoryMb", "4096")));

        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("machineTypeMapping.2")
            .hasMessageContaining("diskGb");
    }

    @Test
    void bind_qemu_rowStoredWithoutWoodshedKeys_leavesThemUnset() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        map.remove("woodshedUrl");
        map.remove("woodshedRegistries");

        QemuConfig config = (QemuConfig) ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, Map.copyOf(map));

        assertThat(config.woodshedUrl()).isNull();
        assertThat(config.woodshedRegistries()).isNull();
    }

    @Test
    void bind_qemu_nullWoodshedValues_stayNull() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        map.put("woodshedUrl", null);
        map.put("woodshedRegistries", null);

        QemuConfig config = (QemuConfig) ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, map);

        assertThat(config.woodshedUrl()).isNull();
        assertThat(config.woodshedRegistries()).isNull();
    }

    @ParameterizedTest
    @EnumSource(names = {"AWS_EC2", "KUBERNETES"})
    void bind_rowStoredWithoutWoodshedKeys_leavesThemUnset(ProviderType type) {
        Map<String, Object> map = TestProviderConfigs.full(type);
        map.remove("woodshedUrl");
        map.remove("woodshedRegistries");

        assertThat(ProviderConfigurations.toConfig(ProviderConfigurations.bind(type, map)))
            .containsEntry("woodshedUrl", null)
            .containsEntry("woodshedRegistries", null);
    }

    @ParameterizedTest
    @EnumSource(names = {"AWS_EC2", "KUBERNETES"})
    void bind_woodshedValues_areNormalizedAndValidatedAsOnQemu(ProviderType type) {
        Map<String, Object> map = TestProviderConfigs.full(type);
        map.put("woodshedUrl", "http://cache:5050/");
        assertThat(ProviderConfigurations.toConfig(ProviderConfigurations.bind(type, map)))
            .containsEntry("woodshedUrl", "http://cache:5050");

        map.put("woodshedUrl", "http://cache/path");
        assertThatThrownBy(() -> ProviderConfigurations.bind(type, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("woodshedUrl");

        map.put("woodshedUrl", null);
        map.put("woodshedRegistries", "docker.io\"]");
        assertThatThrownBy(() -> ProviderConfigurations.bind(type, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("woodshedRegistries");
    }

    @Test
    void toConfig_qemuPlatformDefaults_storesNoWoodshedValues() {
        assertThat(ProviderConfigurations.toConfig(QemuConfig.platformDefaults()))
            .containsEntry("woodshedUrl", null)
            .containsEntry("woodshedRegistries", null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void bind_qemu_blankWoodshedUrl_bindsNull(String url) {
        assertThat(bindQemuWith("woodshedUrl", url).woodshedUrl()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://10.0.2.2:5050/", "http://10.0.2.2:5050"})
    void bind_qemu_woodshedUrl_dropsTrailingSlash(String url) {
        assertThat(bindQemuWith("woodshedUrl", url).woodshedUrl()).isEqualTo("http://10.0.2.2:5050");
    }

    @Test
    void bind_qemu_woodshedUrlAndRegistries_acceptHttpsHostAndPort() {
        assertThat(bindQemuWith("woodshedUrl", "https://cache.example-1.com").woodshedUrl())
            .isEqualTo("https://cache.example-1.com");
        assertThat(bindQemuWith("woodshedRegistries", "localhost:5000,quay.io").woodshedRegistries())
            .isEqualTo("localhost:5000,quay.io");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ftp://x", "http://x\"\n", "http://x\n", "http://x/path", "http://u@x", "http://x:port",
        "http://x//", "http://$(id)", "10.0.2.2:5050",
        "http://x:0", "http://x:65536", "http://x:999999", "http://x:99999999999999999999"})
    void bind_qemu_invalidWoodshedUrl_rejected(String url) {
        assertThatThrownBy(() -> bindQemuWith("woodshedUrl", url))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("woodshedUrl");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "docker.io,../etc", "docker.io,", ",docker.io", "docker.io, ghcr.io", "docker.io\n",
        "Docker.io", "docker.io;id", "host:port",
        ".", "..", "-x", "x-", "a..b", "a.-b", "a-.b", ".a", "a.", "docker.io,..",
        "host:0", "host:65536", "host:999999", "host:"})
    void bind_qemu_invalidWoodshedRegistries_rejected(String registries) {
        assertThatThrownBy(() -> bindQemuWith("woodshedRegistries", registries))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("woodshedRegistries");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "1", "a--b.c-1", "host:1", "host:65535", "10.0.2.2:5050"})
    void bind_qemu_validRegistryHost_accepted(String registry) {
        assertThat(bindQemuWith("woodshedRegistries", registry).woodshedRegistries()).isEqualTo(registry);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://x:1", "http://x:65535"})
    void bind_qemu_woodshedUrlPortBounds_accepted(String url) {
        assertThat(bindQemuWith("woodshedUrl", url).woodshedUrl()).isEqualTo(url);
    }

    private static QemuConfig bindQemuWith(String key, String value) {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        map.put(key, value);
        return (QemuConfig) ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, map);
    }

    @Test
    void bind_container_nullEngineUrl_allowed() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.CONTAINER);
        map.put("engineUrl", null);

        ContainerConfig config = (ContainerConfig) ProviderConfigurations.bind(ProviderType.CONTAINER, map);

        assertThat(config.engineUrl()).isNull();
    }

    @Test
    void bind_unknownKey_rejectedNamingKey() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.AWS_EC2);
        map.put("regoin", "x");

        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.AWS_EC2, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageStartingWith("aws-ec2 config: ")
            .hasMessageContaining("regoin");
    }

    @Test
    void bind_missingComponent_rejectedNamingIt() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.AWS_EC2);
        map.remove("region");

        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.AWS_EC2, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("region");
    }

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void bind_eachComponentRemoved_rejectedNamingIt(ProviderType type) {
        for (var component : ProviderConfigurations.configClass(type).getRecordComponents()) {
            if ((type == ProviderType.QEMU_LOCAL || type == ProviderType.AWS_EC2)
                    && OPTIONAL_WOODSHED_KEYS.contains(component.getName())
                || type == ProviderType.KUBERNETES && !component.getName().equals("namespace")) {
                continue;
            }
            Map<String, Object> map = TestProviderConfigs.full(type);
            map.remove(component.getName());

            assertThatThrownBy(() -> ProviderConfigurations.bind(type, map))
                .as("%s missing %s", type, component.getName())
                .isInstanceOf(ProviderConfigurationException.class)
                .hasMessageContaining(component.getName());
        }
    }

    @Test
    void bind_numberLeaf_rejected() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        map.put("sshPortRangeStart", 49152);

        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("sshPortRangeStart")
            .hasMessageContaining("number");
    }

    @Test
    void bind_booleanLeaf_rejected() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        map.put("enableKvm", true);

        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("enableKvm")
            .hasMessageContaining("boolean");
    }

    @Test
    void bind_arrayLeaf_rejected() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.AWS_EC2);
        map.put("region", List.of("us-east-1"));

        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.AWS_EC2, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("region")
            .hasMessageContaining("array");
    }

    @Test
    void bind_nestedNumberLeaf_namesDottedPath() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.AWS_EC2);
        map.put("machineTypeMapping", Map.of("2", 5));

        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.AWS_EC2, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("machineTypeMapping.2");
    }

    @Test
    void bind_nullPrimitive_rejected() {
        Map<String, Object> kvm = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        kvm.put("enableKvm", null);
        Map<String, Object> port = TestProviderConfigs.full(ProviderType.QEMU_LOCAL);
        port.put("sshPortRangeStart", null);

        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, kvm))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("enableKvm");
        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.QEMU_LOCAL, port))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("sshPortRangeStart");
    }

    @Test
    void bind_nestedMapForStringComponent_rejected() {
        Map<String, Object> map = TestProviderConfigs.full(ProviderType.AWS_EC2);
        map.put("region", Map.of("a", "b"));

        assertThatThrownBy(() -> ProviderConfigurations.bind(ProviderType.AWS_EC2, map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("region");
    }

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void toConfig_thenBind_roundTrips(ProviderType type) {
        ProviderConfiguration<?> first = ProviderConfigurations.bind(type, TestProviderConfigs.full(type));

        ProviderConfiguration<?> second = ProviderConfigurations.bind(type, ProviderConfigurations.toConfig(first));

        assertThat(second).isEqualTo(first);
    }

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void toConfig_emitsOnlyStringLeavesAndNulls(ProviderType type) {
        Map<String, Object> config = ProviderConfigurations.toConfig(
            ProviderConfigurations.bind(type, TestProviderConfigs.full(type)));

        assertOnlyStringLeaves(config);
    }

    @Test
    @SuppressWarnings("unchecked")
    void toConfig_qemuMachineTypeMappingKeysBecomeStrings() {
        Map<String, Object> config = ProviderConfigurations.toConfig(QemuConfig.platformDefaults());

        assertThat(((Map<String, ?>) config.get("machineTypeMapping")).keySet()).containsExactlyInAnyOrder("2", "4", "8");
    }

    @Test
    void toConfig_pathLeavesArePlainPaths() {
        Map<String, Object> qemu = ProviderConfigurations.toConfig(QemuConfig.platformDefaults());
        Map<String, Object> container = ProviderConfigurations.toConfig(ContainerConfig.defaults());
        Map<String, Object> spaced = ProviderConfigurations.toConfig(
            QemuConfig.builder().baseImagePath(Path.of("/tmp/x y/base.qcow2")).build());

        assertThat(qemu).containsEntry("baseImagePath", "/tmp/orchard/images/base.qcow2");
        assertThat(qemu).containsEntry("vmStoragePath",
            Path.of(System.getProperty("user.home"), ".orchard", "data", "vms").toString());
        assertThat(container).containsEntry("workspaceRoot",
            Path.of(System.getProperty("user.home"), ".orchard", "plots").toString());
        assertThat(spaced).containsEntry("baseImagePath", "/tmp/x y/base.qcow2");
    }

    @Test
    void toConfig_preservesNullLeaf() {
        Map<String, Object> config = ProviderConfigurations.toConfig(ContainerConfig.defaults());

        assertThat(config).containsEntry("engineUrl", null);
    }

    private static void assertOnlyStringLeaves(Map<?, ?> map) {
        map.forEach((key, value) -> {
            assertThat(key).isInstanceOf(String.class);
            if (value instanceof Map<?, ?> nested) {
                assertOnlyStringLeaves(nested);
            } else {
                assertThat(value == null || value instanceof String)
                    .as("leaf '%s' is %s", key, Objects.toString(value, "null")).isTrue();
            }
        });
    }

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void configClass_everyType_isAProviderConfiguration(ProviderType type) {
        assertThat(ProviderConfiguration.class.isAssignableFrom(ProviderConfigurations.configClass(type))).isTrue();
    }
}
