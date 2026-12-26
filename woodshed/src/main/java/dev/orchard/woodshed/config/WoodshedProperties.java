package dev.orchard.woodshed.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

@ConfigurationProperties("orchard.woodshed")
public record WoodshedProperties(
        @DefaultValue Storage storage,
        @DefaultValue Map<String, Upstream> upstreams,
        @DefaultValue("5s") Duration connectTimeout,
        @DefaultValue("30s") Duration idleReadTimeout) {

    public record Storage(@DefaultValue("file") StorageType type, @DefaultValue FileStorage file) {
    }

    /** Where blobs and manifests are kept. A value with no implementation fails startup. */
    public enum StorageType { FILE }

    public record FileStorage(Path basePath) {
    }

    public record Upstream(URI url) {
    }
}
