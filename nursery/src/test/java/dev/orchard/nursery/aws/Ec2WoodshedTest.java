package dev.orchard.nursery.aws;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.core.model.VmPlot;
import dev.orchard.core.model.VmSpec;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.nursery.ProviderFactory;
import dev.orchard.nursery.woodshed.WoodshedCloudInit;
import dev.orchard.nursery.woodshed.WoodshedDefaults;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/** What an EC2 instance is told about Woodshed. */
class Ec2WoodshedTest {

    private static final String KEY = "ssh-ed25519 AAAA testkey orchard@test";
    private static final String URL = "http://cache.internal:5050";
    private static final String DEFAULT_REGISTRIES = "docker.io,mcr.microsoft.com,ghcr.io";
    private static final DevcontainerCliConfig CLI = new DevcontainerCliConfig("0.87.0", 0, 0);

    /** The user data as it was before Woodshed existed. */
    private static final String WITHOUT_WOODSHED = """
        #cloud-config
        users:
          - name: cultivator
            sudo: ALL=(ALL) NOPASSWD:ALL
            shell: /bin/bash
            ssh_authorized_keys:
              - ssh-ed25519 AAAA testkey orchard@test
        packages:
          - docker.io
          - git
          - curl
        runcmd:
          - curl -fsSL https://deb.nodesource.com/setup_20.x | bash -
          - apt-get install -y nodejs
          - npm install -g @devcontainers/cli@0.87.0
          - systemctl enable --now docker
          - usermod -aG docker cultivator
          - mkdir -p /workspace
          - chown cultivator:cultivator /workspace
        """;

    @TempDir
    Path directory;

    @Test
    void withoutAUrlTheUserDataIsUnchanged() {
        assertThat(Ec2UserData.render(KEY, "0.87.0")).isEqualTo(WITHOUT_WOODSHED);
        assertThat(Ec2UserData.render(KEY, List.of(), "0.87.0", null, "quay.io")).isEqualTo(WITHOUT_WOODSHED);
    }

    @Test
    void withAUrlDockerIsPointedAtItBeforeThePackagesAndCheckedFirst() {
        String userData = Ec2UserData.render(KEY, List.of(), "0.87.0", URL, "docker.io");

        assertThat(userData).isEqualTo(WITHOUT_WOODSHED
            .replace("packages:\n", WoodshedCloudInit.writeFiles(URL, "docker.io") + "packages:\n")
            .replace("runcmd:\n", "runcmd:\n" + WoodshedCloudInit.bootCheck(URL, "docker.io")));
        Map<String, Object> yaml = new Yaml().load(userData);
        assertThat(yaml).containsKeys("users", "write_files", "packages", "runcmd");
    }

    @Test
    void aLaunchedInstanceGetsItsInstancesSettings() throws IOException {
        assertThat(launchedUserData(config(URL, "quay.io"))).contains(URL, "certs.d/quay.io/hosts.toml")
            .doesNotContain("certs.d/docker.io");
        assertThat(launchedUserData(config(URL, null))).contains("certs.d/docker.io", "certs.d/ghcr.io");
        assertThat(launchedUserData(config(null, "quay.io"))).doesNotContain("write_files", "quay.io");
    }

    @Test
    void theFactoryFillsUnsetValuesFromTheDeployments() {
        Ec2Config fallback = built(null, null, URL, "quay.io");
        assertThat(fallback.woodshedUrl()).isEqualTo(URL);
        assertThat(fallback.woodshedRegistries()).isEqualTo("quay.io");

        Ec2Config own = built("http://own:6000", "ghcr.io", URL, "quay.io");
        assertThat(own.woodshedUrl()).isEqualTo("http://own:6000");
        assertThat(own.woodshedRegistries()).isEqualTo("ghcr.io");

        Ec2Config off = built(null, null, null, null);
        assertThat(off.woodshedUrl()).isNull();
        assertThat(off.woodshedRegistriesOrDefault()).isEqualTo(DEFAULT_REGISTRIES);
    }

    private static Ec2Config built(String url, String registries, String deployedUrl, String deployedRegistries) {
        Map<String, Object> config = new LinkedHashMap<>(ProviderConfigurations.toConfig(config(url, registries, null)));
        ProviderFactory factory = new ProviderFactory(new FruitGrower(), CLI,
            new WoodshedDefaults(deployedUrl, deployedRegistries));
        try (var provider = (Ec2GroveProvider) factory.build(
                ProviderInstance.create("aws", ProviderType.AWS_EC2, config))) {
            return provider.config();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private Ec2Config config(String url, String registries) throws IOException {
        Path key = directory.resolve("key");
        Files.writeString(Path.of(key + ".pub"), KEY);
        return config(url, registries, key);
    }

    private static Ec2Config config(String url, String registries, Path key) {
        return new Ec2Config("us-east-1", "ami-1", "key-1", "sg-1", "subnet-1", Map.of(2, "t3.small"),
            Ec2Config.IpMode.AUTO, key, url, registries);
    }

    private String launchedUserData(Ec2Config config) {
        Ec2Operations operations = mock(Ec2Operations.class);
        var provider = new Ec2GroveProvider(UUID.randomUUID(), "test", config, operations,
            mock(Ec2InstanceWaiter.class), CLI, new FruitGrower());
        provider.plantSubstrate(
            VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()))).join();
        var params = ArgumentCaptor.forClass(Ec2Operations.RunInstanceParams.class);
        verify(operations, timeout(5000)).runInstance(params.capture());
        return new String(Base64.getDecoder().decode(params.getValue().userDataBase64()), StandardCharsets.UTF_8);
    }
}
