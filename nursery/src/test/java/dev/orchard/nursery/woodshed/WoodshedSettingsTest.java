package dev.orchard.nursery.woodshed;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WoodshedSettingsTest {

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void blankValuesAreUnset(String blank) {
        assertThat(new WoodshedSettings(blank, blank, null, null)).isEqualTo(new WoodshedSettings(null, null, null, null));
    }

    @Test
    void unsetIsOffWithTheBuiltInRegistries() {
        WoodshedSettings settings = new WoodshedSettings(null, null, null, null);

        assertThat(settings.url()).isNull();
        assertThat(settings.registriesOrDefault()).isEqualTo("docker.io,mcr.microsoft.com,ghcr.io");
    }

    @Test
    void valuesAreKeptWithoutATrailingSlash() {
        WoodshedSettings settings = new WoodshedSettings("http://10.0.2.2:5050/", "quay.io,localhost:5000", null, null);

        assertThat(settings.url()).isEqualTo("http://10.0.2.2:5050");
        assertThat(settings.registriesOrDefault()).isEqualTo("quay.io,localhost:5000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://cache.example-1.com", "http://x:1", "http://x:65535"})
    void validUrlsAreAccepted(String url) {
        assertThat(new WoodshedSettings(url, null, null, null).url()).isEqualTo(url);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "1", "a--b.c-1", "host:1", "host:65535", "10.0.2.2:5050"})
    void validRegistriesAreAccepted(String registry) {
        assertThat(new WoodshedSettings(null, registry, null, null).registries()).isEqualTo(registry);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ftp://x", "http://x\"\n", "http://x\n", "http://x/path", "http://u@x", "http://x:port",
        "http://x//", "http://$(id)", "10.0.2.2:5050",
        "http://x:0", "http://x:65536", "http://x:999999", "http://x:99999999999999999999"})
    void invalidUrlsAreRejected(String url) {
        assertThatThrownBy(() -> new WoodshedSettings(url, null, null, null))
            .hasMessageContaining("orchard.woodshed.url");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "docker.io,../etc", "docker.io,", ",docker.io", "docker.io, ghcr.io", "docker.io\n",
        "Docker.io", "docker.io;id", "host:port",
        ".", "..", "-x", "x-", "a..b", "a.-b", "a-.b", ".a", "a.", "docker.io,..",
        "host:0", "host:65536", "host:999999", "host:"})
    void invalidRegistriesAreRejected(String registries) {
        assertThatThrownBy(() -> new WoodshedSettings(null, registries, null, null))
            .hasMessageContaining("orchard.woodshed.registries");
    }

    @Test
    void theBuildKitConfigKeyDefaultsWhenItsConfigMapIsNamed() {
        WoodshedSettings settings = new WoodshedSettings("http://woodshed:5050", null, "woodshed-mirror", null);

        assertThat(settings.buildkitConfigMap()).isEqualTo("woodshed-mirror");
        assertThat(settings.buildkitConfigKey()).isEqualTo("buildkitd.toml");
    }

    @Test
    void theBuildKitSettingsAreOffWhenUnset() {
        WoodshedSettings settings = new WoodshedSettings("http://woodshed:5050", null, " ", "");

        assertThat(settings.buildkitConfigMap()).isNull();
        assertThat(settings.buildkitConfigKey()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Woodshed", "-mirror", "mirror-", "a..b", "a/b", "a_b"})
    void invalidConfigMapNamesAreRejected(String name) {
        assertThatThrownBy(() -> new WoodshedSettings(null, null, name, null))
            .hasMessageContaining("orchard.woodshed.buildkit-config-map");
    }

    @Test
    void aConfigMapNameOrKeyOver253CharactersIsRejected() {
        String tooLong = "x".repeat(254);
        assertThatThrownBy(() -> new WoodshedSettings(null, null, tooLong, null))
            .hasMessageContaining("orchard.woodshed.buildkit-config-map");
        assertThatThrownBy(() -> new WoodshedSettings(null, null, "mirror", tooLong))
            .hasMessageContaining("orchard.woodshed.buildkit-config-key");
    }

    @ParameterizedTest
    @ValueSource(strings = {"..", ".", "a/b", "a b"})
    void invalidConfigMapKeysAreRejected(String key) {
        assertThatThrownBy(() -> new WoodshedSettings(null, null, "mirror", key))
            .hasMessageContaining("orchard.woodshed.buildkit-config-key");
    }

    @Test
    void aKeyWithoutAConfigMapIsRejected() {
        assertThatThrownBy(() -> new WoodshedSettings(null, null, null, "buildkitd.toml"))
            .hasMessageContaining("orchard.woodshed.buildkit-config-map");
    }
}
