package dev.orchard.nursery.qemu;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The deployment's Woodshed, used by every QEMU provider instance that does not set its own value.
 * Validated like the same values on {@link QemuConfig}, so a bad one fails startup.
 *
 * @param url        base URL of Woodshed as the VM reaches it; null or blank is unset
 * @param registries comma-separated registry hosts to pull through Woodshed; null is unset
 */
@ConfigurationProperties("orchard.woodshed")
public record WoodshedDefaults(String url, String registries) {

    public WoodshedDefaults {
        url = QemuConfig.normalizeWoodshedUrl("orchard.woodshed.url", url);
        registries = QemuConfig.validateWoodshedRegistries("orchard.woodshed.registries", registries);
    }
}
