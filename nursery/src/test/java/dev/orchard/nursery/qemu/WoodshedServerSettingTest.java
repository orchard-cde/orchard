package dev.orchard.nursery.qemu;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.nursery.ProviderFactory;
import dev.orchard.nursery.woodshed.WoodshedSettings;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The server's Woodshed setting reaches the cloud-init of a provider built from a stored instance. */
class WoodshedServerSettingTest {

    private static final DevcontainerCliConfig CLI = new DevcontainerCliConfig("0.87.0", 0, 0);

    @Test
    void theSettingReachesTheGuest() {
        assertThat(userData(new WoodshedSettings("http://10.0.2.2:5050", "quay.io", null, null)))
            .contains("http://10.0.2.2:5050", "/etc/docker/certs.d/quay.io/hosts.toml")
            .doesNotContain("certs.d/docker.io");
    }

    @Test
    void withoutAUrlTheGuestKnowsNothingOfWoodshed() {
        assertThat(userData(new WoodshedSettings(null, "quay.io", null, null)))
            .doesNotContain("write_files", "hosts.toml", "quay.io");
    }

    private static String userData(WoodshedSettings woodshed) {
        ProviderInstance instance = ProviderInstance.create("p", ProviderType.QEMU_LOCAL,
            ProviderConfigurations.toConfig(QemuConfig.platformDefaults()));
        try (var provider = (QemuGroveProvider) new ProviderFactory(new FruitGrower(), CLI, woodshed)
                .build(instance)) {
            return ((DefaultQemuCommands) provider.commands()).userData("");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
