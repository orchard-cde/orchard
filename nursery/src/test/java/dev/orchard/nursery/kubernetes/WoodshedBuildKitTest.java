package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.nursery.ProviderFactory;
import dev.orchard.nursery.woodshed.WoodshedSettings;
import io.kubernetes.client.openapi.models.V1Container;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1Volume;
import io.kubernetes.client.openapi.models.V1VolumeMount;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What a plant pod's BuildKit is told about the Woodshed mirror, and the probe that decides it. */
class WoodshedBuildKitTest {

    private static final PodPlot PLOT = new PodPlot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
        PlotState.GERMINATING, Instant.now(), null, Path.of("/w"), new ContainerSpec(2, 2048), null,
        "groves", "grove-x", 20);

    private static final KubernetesConfig CONFIG = new KubernetesConfig("groves", null, null, null, null, null,
        null, null, null, null, null, null, null, null);

    private static final WoodshedBuildKit.Mirror MIRROR = new WoodshedBuildKit.Mirror("woodshed-mirror", "buildkitd.toml");

    @TempDir
    Path directory;

    private static V1Container buildkitd(V1Pod pod) {
        return pod.getSpec().getInitContainers().getFirst();
    }

    @Test
    void withoutAMirrorThePlantPodIsUnchanged() {
        V1Pod pod = GrovePodSpec.plantPod(PLOT, CONFIG, null);

        assertThat(buildkitd(pod).getArgs()).containsExactly("--addr", "unix:///shared/buildkitd.sock",
            "--oci-worker-no-process-sandbox");
        assertThat(buildkitd(pod).getVolumeMounts()).extracting(V1VolumeMount::getName)
            .doesNotContain("buildkit-mirror");
        assertThat(pod.getSpec().getVolumes()).extracting(V1Volume::getName).doesNotContain("buildkit-mirror");
    }

    @Test
    void aMirrorIsMountedFromItsConfigMapAndBuildKitIsToldWhereItIs() {
        V1Pod pod = GrovePodSpec.plantPod(PLOT, CONFIG, MIRROR);

        assertThat(buildkitd(pod).getArgs()).containsSubsequence("--addr", "unix:///shared/buildkitd.sock",
            "--config", "/etc/buildkit-mirror/buildkitd.toml");
        assertThat(buildkitd(pod).getVolumeMounts()).anySatisfy(mount -> {
            assertThat(mount.getName()).isEqualTo("buildkit-mirror");
            assertThat(mount.getMountPath()).isEqualTo("/etc/buildkit-mirror");
            assertThat(mount.getReadOnly()).isTrue();
        });
        assertThat(pod.getSpec().getVolumes()).anySatisfy(volume -> {
            assertThat(volume.getName()).isEqualTo("buildkit-mirror");
            assertThat(volume.getConfigMap().getName()).isEqualTo("woodshed-mirror");
        });
    }

    @Test
    void theProbeRunsWithoutAShellAndTakesTheURLAsOneArgument() {
        V1Pod probe = GrovePodSpec.probePod(PLOT, CONFIG, "http://woodshed:5050");
        V1Container container = probe.getSpec().getContainers().getFirst();

        assertThat(probe.getMetadata().getName()).isEqualTo("grove-x-probe");
        assertThat(probe.getMetadata().getLabels()).containsEntry("orchard.org/role", "probe");
        assertThat(container.getCommand()).containsExactly("wget", "-q", "-O", "/dev/null", "-T", "5",
            "http://woodshed:5050/v2/");
        assertThat(probe.getSpec().getRestartPolicy()).isEqualTo("Never");
        assertThat(container.getSecurityContext().getPrivileged()).isNull();
        assertThat(container.getSecurityContext().getRunAsNonRoot()).isTrue();
        assertThat(container.getSecurityContext().getCapabilities().getDrop()).containsExactly("ALL");
    }

    @Test
    void theFactoryHandsItsProvidersTheServersSetting() throws Exception {
        Path kubeconfig = Files.writeString(directory.resolve("kubeconfig"), """
            apiVersion: v1
            kind: Config
            clusters: [{name: c, cluster: {server: "http://127.0.0.1:1"}}]
            users: [{name: u, user: {}}]
            contexts: [{name: c, context: {cluster: c, user: u}}]
            current-context: c
            """);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("namespace", "groves");
        config.put("kubeconfig", kubeconfig.toString());
        WoodshedSettings setting = new WoodshedSettings("http://deployed:5050", "quay.io", null, null);
        try (var provider = (KubernetesGroveProvider) new ProviderFactory(new FruitGrower(),
                new DevcontainerCliConfig("0.87.0", 0, 0), setting)
                .build(ProviderInstance.create("k", ProviderType.KUBERNETES, config))) {
            assertThat(provider.woodshed()).isEqualTo(setting);
        }
    }
}
