package dev.orchard.nursery.qemu;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The deployment's Woodshed, used by every QEMU provider instance that does not set its own value.
 * A blank value is unset, as an empty environment variable is meant to be. Any other value is validated
 * like the same one on {@link QemuConfig}, so a bad one fails startup.
 *
 * @param url        base URL of Woodshed as the VM reaches it; null or blank is unset
 * @param registries comma-separated registry hosts to pull through Woodshed; null or blank is unset
 */
@ConfigurationProperties("orchard.woodshed")
public record WoodshedDefaults(String url, String registries) {

    public WoodshedDefaults {
        url = QemuConfig.normalizeWoodshedUrl("orchard.woodshed.url", url);
        registries = registries == null || registries.isBlank()
            ? null
            : QemuConfig.validateWoodshedRegistries("orchard.woodshed.registries", registries);
    }
}
