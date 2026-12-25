package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfigurationException;
import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.vine.KubernetesRetry;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


class KubernetesConfigTest {

    private static Map<String, Object> map() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("namespace", "groves");
        map.put("buildNamespace", "builds");
        map.put("builderImage", "registry.example.com/builder:1");
        map.put("buildkitImage", "registry.example.com/buildkit:1");
        map.put("pauseImage", "registry.example.com/pause:1");
        map.put("storageClass", "fast");
        map.put("kubeconfig", "/etc/orchard/kubeconfig");
        map.put("readyTimeoutSeconds", "1");
        map.put("setupTimeoutSeconds", "2");
        map.put("buildTimeoutSeconds", "3");
        map.put("deleteTimeoutSeconds", "4");
        map.put("closeDrainTimeoutSeconds", "5");
        map.put("apiRetries", "6");
        map.put("apiRetryDelayMillis", "7");
        map.put("apiRetryTimeoutSeconds", "8");
        return map;
    }

    private static KubernetesConfig bind(Map<String, Object> map) {
        return (KubernetesConfig) ProviderConfigurations.bind(ProviderType.KUBERNETES, map);
    }

    @Test
    void bindsEveryField() {
        assertThat(bind(map())).isEqualTo(new KubernetesConfig(
            "groves", "builds", "registry.example.com/builder:1", "registry.example.com/buildkit:1",
            "registry.example.com/pause:1", "fast", Path.of("/etc/orchard/kubeconfig"), 1, 2, 3, 4, 5, 6, 7, 8));
    }

    @Test
    void apiRetrySettingsReachTheRetry() {
        assertThat(bind(map()).retry())
            .isEqualTo(new KubernetesRetry(6, Duration.ofMillis(7), Duration.ofSeconds(8)));
        assertThat(bind(Map.of("namespace", "groves")).retry()).isEqualTo(KubernetesRetry.DEFAULT);
    }

    @Test
    void apiRetriesMayBeZeroButNotNegative() {
        Map<String, Object> map = map();
        map.put("apiRetries", "0");
        assertThat(bind(map).apiRetries()).isZero();

        map.put("apiRetries", "-1");
        assertThatThrownBy(() -> bind(map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("apiRetries");
    }

    @Test
    void blankOptionalValuesBindAsNull() {
        Map<String, Object> map = map();
        map.put("storageClass", " ");
        map.put("kubeconfig", "");

        assertThat(bind(map).storageClass()).isNull();
        assertThat(bind(map).kubeconfig()).isNull();
    }

    @Test
    void unknownKeyRejected() {
        Map<String, Object> map = map();
        map.put("namepsace", "x");

        assertThatThrownBy(() -> bind(map))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("namepsace");
    }

    @Test
    void onlyNamespaceIsRequired() {
        assertThat(bind(Map.of("namespace", "groves")))
            .isEqualTo(new KubernetesConfig("groves", "groves-build", "ubuntu:latest", "moby/buildkit:rootless",
                "registry.k8s.io/pause:3.10.1", null, null, 300, 900, 3600, 120, 600, 5, 100, 8));
    }

    @Test
    void blankBuildNamespaceAndImagesTakeTheDefaults() {
        for (String value : new String[] {"", "  ", null}) {
            Map<String, Object> map = map();
            map.put("buildNamespace", value);
            map.put("builderImage", value);
            map.put("buildkitImage", value);
            map.put("pauseImage", value);

            assertThat(bind(map).buildNamespace()).isEqualTo("groves-build");
            assertThat(bind(map).builderImage()).isEqualTo("ubuntu:latest");
            assertThat(bind(map).buildkitImage()).isEqualTo("moby/buildkit:rootless");
            assertThat(bind(map).pauseImage()).isEqualTo("registry.k8s.io/pause:3.10.1");
        }
    }

    @Test
    void blankTimeoutsTakeTheDefaults() {
        for (String value : new String[] {"", "  ", null}) {
            Map<String, Object> map = map();
            map.put("readyTimeoutSeconds", value);
            map.put("buildTimeoutSeconds", value);

            assertThat(bind(map).readyTimeoutSeconds()).isEqualTo(300);
            assertThat(bind(map).buildTimeoutSeconds()).isEqualTo(3600);
        }
    }

    @Test
    void aTimeoutThatIsNotAPositiveWholeNumberIsRejected() {
        for (String field : new String[] {"readyTimeoutSeconds", "setupTimeoutSeconds", "buildTimeoutSeconds",
            "deleteTimeoutSeconds", "closeDrainTimeoutSeconds", "apiRetryDelayMillis", "apiRetryTimeoutSeconds"}) {
            for (String value : new String[] {"0", "-1", "5m", "1.5"}) {
                Map<String, Object> map = map();
                map.put(field, value);

                assertThatThrownBy(() -> bind(map))
                    .as(field + "=" + value)
                    .isInstanceOf(ProviderConfigurationException.class)
                    .hasMessageContaining(field);
            }
        }
    }

    @Test
    void blankOrAbsentNamespaceRejected() {
        for (String value : new String[] {"", "  ", null}) {
            Map<String, Object> map = map();
            map.put("namespace", value);

            assertThatThrownBy(() -> bind(map))
                .isInstanceOf(ProviderConfigurationException.class)
                .hasMessageStartingWith("kubernetes config: ")
                .hasMessageContaining("namespace");
        }
        Map<String, Object> absent = map();
        absent.remove("namespace");

        assertThatThrownBy(() -> bind(absent))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageContaining("namespace");
    }

    @Test
    void namespacesAndKubeconfigRelocate() {
        assertThat(bind(map()).relocatingFields()).containsOnly(
            Map.entry("namespace", "groves"), Map.entry("buildNamespace", "builds"),
            Map.entry("kubeconfig", Path.of("/etc/orchard/kubeconfig")));
    }

    @Test
    void aDerivedBuildNamespaceTooLongForKubernetesIsRejected() {
        assertThat(bind(Map.of("namespace", "a".repeat(57))).buildNamespace()).hasSize(63);

        assertThatThrownBy(() -> bind(Map.of("namespace", "a".repeat(58))))
            .isInstanceOf(ProviderConfigurationException.class)
            .hasMessageStartingWith("kubernetes config: ")
            .hasMessageContaining("buildNamespace")
            .hasMessageContaining("63");
        assertThat(bind(Map.of("namespace", "a".repeat(58), "buildNamespace", "builds")).buildNamespace())
            .isEqualTo("builds");
    }
}
