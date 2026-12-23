package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfigurationException;
import dev.orchard.nursery.ProviderConfigurations;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KubernetesConfigTest {

    private static Map<String, Object> map() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("namespace", "groves");
        map.put("hostImage", "ghcr.io/orchard-cde/grove-host:1");
        map.put("storageClass", "fast");
        map.put("kubeconfig", "/etc/orchard/kubeconfig");
        return map;
    }

    private static KubernetesConfig bind(Map<String, Object> map) {
        return (KubernetesConfig) ProviderConfigurations.bind(ProviderType.KUBERNETES, map);
    }

    @Test
    void bindsTheFourStrings() {
        assertThat(bind(map())).isEqualTo(new KubernetesConfig(
            "groves", "ghcr.io/orchard-cde/grove-host:1", "fast", Path.of("/etc/orchard/kubeconfig")));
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

    @ParameterizedTest
    @ValueSource(strings = {"namespace", "hostImage"})
    void blankRequiredValueRejected(String key) {
        for (String value : new String[] {"", "  ", null}) {
            Map<String, Object> map = map();
            map.put(key, value);

            assertThatThrownBy(() -> bind(map))
                .isInstanceOf(ProviderConfigurationException.class)
                .hasMessageStartingWith("kubernetes config: ")
                .hasMessageContaining(key);
        }
    }

    @Test
    void namespaceAndKubeconfigRelocate() {
        assertThat(bind(map()).relocatingFields()).containsOnly(
            Map.entry("namespace", "groves"), Map.entry("kubeconfig", Path.of("/etc/orchard/kubeconfig")));
    }
}
