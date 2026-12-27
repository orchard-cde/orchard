package dev.orchard.nursery.qemu;

import dev.orchard.nursery.woodshed.WoodshedDefaults;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.nursery.ProviderFactory;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The cloud-init of a provider built from a stored instance, under the deployment's Woodshed settings. */
class WoodshedFallbackTest {

    private static final DevcontainerCliConfig CLI = new DevcontainerCliConfig("0.87.0", 0, 0);
    private static final String DEPLOYED_URL = "http://10.0.2.2:5050";
    private static final String OWN_URL = "http://10.0.2.2:6000";
    private static final String DEFAULT_REGISTRIES = "docker.io,mcr.microsoft.com,ghcr.io";

    @Test
    void offEverywhereRendersTheSameAsNoWoodshedSettingsAtAll() {
        assertThat(userData(null, null, null, null)).isEqualTo(direct(null, null)).doesNotContain("write_files");
        assertThat(userData(null, "quay.io", null, "ghcr.io")).isEqualTo(direct(null, null));
    }

    @Test
    void unsetInstanceValuesUseTheDeployments() {
        assertThat(userData(null, null, DEPLOYED_URL, "quay.io")).isEqualTo(direct(DEPLOYED_URL, "quay.io"));
    }

    @Test
    void instanceValuesOverrideTheDeployments() {
        assertThat(userData(OWN_URL, "ghcr.io", DEPLOYED_URL, "quay.io")).isEqualTo(direct(OWN_URL, "ghcr.io"));
    }

    @Test
    void urlAndRegistriesFallBackIndependently() {
        assertThat(userData(OWN_URL, null, DEPLOYED_URL, "quay.io")).isEqualTo(direct(OWN_URL, "quay.io"));
        assertThat(userData(null, "ghcr.io", DEPLOYED_URL, "quay.io")).isEqualTo(direct(DEPLOYED_URL, "ghcr.io"));
    }

    @Test
    void registriesSetNowhereAreTheBuiltInList() {
        assertThat(userData(null, null, DEPLOYED_URL, null)).isEqualTo(direct(DEPLOYED_URL, DEFAULT_REGISTRIES));
        assertThat(userData(OWN_URL, null, null, null)).isEqualTo(direct(OWN_URL, DEFAULT_REGISTRIES));
    }

    @Test
    void blankDeploymentRegistriesAreTheBuiltInList() {
        assertThat(userData(null, null, DEPLOYED_URL, "")).isEqualTo(direct(DEPLOYED_URL, DEFAULT_REGISTRIES));
    }

    @Test
    void blankInstanceUrlUsesTheDeployments() {
        assertThat(userData("", null, DEPLOYED_URL, null)).isEqualTo(direct(DEPLOYED_URL, DEFAULT_REGISTRIES));
    }

    @Test
    void theStoredConfigIsLeftAlone() throws Exception {
        ProviderInstance instance = instance(null, null);
        Map<String, Object> before = new LinkedHashMap<>(instance.config());

        build(instance, DEPLOYED_URL, "quay.io").close();

        assertThat(instance.config()).isEqualTo(before);
    }

    private static String userData(String url, String registries, String deployedUrl, String deployedRegistries) {
        try (QemuGroveProvider provider = build(instance(url, registries), deployedUrl, deployedRegistries)) {
            return ((DefaultQemuCommands) provider.commands()).userData("");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static QemuGroveProvider build(ProviderInstance instance, String deployedUrl, String deployedRegistries) {
        ProviderFactory factory = new ProviderFactory(new FruitGrower(), CLI,
            new WoodshedDefaults(deployedUrl, deployedRegistries));
        return (QemuGroveProvider) factory.build(instance);
    }

    private static ProviderInstance instance(String url, String registries) {
        Map<String, Object> config = new LinkedHashMap<>(
            ProviderConfigurations.toConfig(QemuConfig.platformDefaults()));
        config.put("woodshedUrl", url);
        config.put("woodshedRegistries", registries);
        return ProviderInstance.create("p", ProviderType.QEMU_LOCAL, config);
    }

    private static String direct(String url, String registries) {
        QemuConfig config = QemuConfig.builder().woodshedUrl(url).woodshedRegistries(registries).build();
        return new DefaultQemuCommands(config, CLI).userData("");
    }
}
