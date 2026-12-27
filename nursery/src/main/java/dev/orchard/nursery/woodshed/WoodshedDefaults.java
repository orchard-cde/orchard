package dev.orchard.nursery.woodshed;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The deployment's Woodshed, used by every provider instance that takes these
 * values and does not set its own.
 * A blank value is unset, as an empty environment variable is meant to be. Any other value is validated
 * like the same one on a provider instance, so a bad one fails startup.
 *
 * @param url        base URL of Woodshed as groves' builds reach it; null or blank is unset
 * @param registries comma-separated registry hosts to pull through Woodshed; null or blank is unset
 */
@ConfigurationProperties("orchard.woodshed")
public record WoodshedDefaults(String url, String registries) {

    public WoodshedDefaults {
        url = Woodshed.normalizeUrl("orchard.woodshed.url", url);
        registries = registries == null || registries.isBlank()
            ? null
            : Woodshed.validateRegistries("orchard.woodshed.registries", registries);
    }
}
