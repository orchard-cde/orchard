package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfigurationException;
import dev.orchard.nursery.ProviderConfigurations;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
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
        map.put("storageClass", "fast");
        map.put("kubeconfig", "/etc/orchard/kubeconfig");
        return map;
    }

    private static KubernetesConfig bind(Map<String, Object> map) {
        return (KubernetesConfig) ProviderConfigurations.bind(ProviderType.KUBERNETES, map);
    }

    @Test
    void bindsTheFiveStrings() {
        assertThat(bind(map())).isEqualTo(new KubernetesConfig(
            "groves", "builds", "registry.example.com/builder:1", "fast", Path.of("/etc/orchard/kubeconfig")));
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
            .isEqualTo(new KubernetesConfig("groves", "groves-build", "ubuntu:26.04", null, null));
    }

    @Test
    void blankBuildNamespaceAndBuilderImageTakeTheDefaults() {
        for (String value : new String[] {"", "  ", null}) {
            Map<String, Object> map = map();
            map.put("buildNamespace", value);
            map.put("builderImage", value);

            assertThat(bind(map).buildNamespace()).isEqualTo("groves-build");
            assertThat(bind(map).builderImage()).isEqualTo("ubuntu:26.04");
        }
    }

    @Test
    void storedHostImageIsIgnored() {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("namespace", "groves");
        stored.put("hostImage", "ghcr.io/orchard-cde/grove-host:1");
        stored.put("storageClass", null);
        stored.put("kubeconfig", null);

        assertThat(bind(stored))
            .isEqualTo(new KubernetesConfig("groves", "groves-build", "ubuntu:26.04", null, null));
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
