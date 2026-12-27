package dev.orchard.nursery.woodshed;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WoodshedDefaultsTest {

    @Test
    void unsetAndBlankUrlAreNull() {
        assertThat(new WoodshedDefaults(null, null)).isEqualTo(new WoodshedDefaults("  ", null));
        assertThat(new WoodshedDefaults("", null).url()).isNull();
        assertThat(new WoodshedDefaults(null, null).registries()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void blankRegistriesAreUnset(String registries) {
        assertThat(new WoodshedDefaults(null, registries).registries()).isNull();
    }

    @Test
    void validValuesAreNormalizedAsOnAProviderInstance() {
        WoodshedDefaults defaults = new WoodshedDefaults("http://10.0.2.2:5050/", "quay.io,localhost:5000");

        assertThat(defaults.url()).isEqualTo("http://10.0.2.2:5050");
        assertThat(defaults.registries()).isEqualTo("quay.io,localhost:5000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://x", "http://x/path", "http://x:0", "10.0.2.2:5050", "http://$(id)"})
    void invalidUrlIsRejectedByPropertyName(String url) {
        assertThatThrownBy(() -> new WoodshedDefaults(url, null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("orchard.woodshed.url");
    }

    @ParameterizedTest
    @ValueSource(strings = {"docker.io, ghcr.io", "docker.io,", "Docker.io", "a..b", "host:65536"})
    void invalidRegistriesAreRejectedByPropertyName(String registries) {
        assertThatThrownBy(() -> new WoodshedDefaults(null, registries))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("orchard.woodshed.registries");
    }
}
