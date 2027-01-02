package org.orchard.nursery.kubernetes;

import org.orchard.core.model.ContainerSpec;
import org.orchard.core.model.PlotState;
import org.orchard.core.model.PodPlot;
import org.orchard.core.model.ProviderInstance;
import org.orchard.core.model.ProviderType;
import org.orchard.nursery.DevcontainerCliConfig;
import org.orchard.nursery.FruitGrower;
import org.orchard.nursery.ProviderFactory;
import org.orchard.nursery.woodshed.WoodshedSettings;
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

/** What a plant pod's BuildKit is told about the Woodshed mirror. */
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
