package dev.orchard.woodshed.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

@ConfigurationProperties("orchard.woodshed")
public record WoodshedProperties(
        Path storagePath,
        @DefaultValue Map<String, Upstream> upstreams,
        @DefaultValue("5s") Duration connectTimeout,
        @DefaultValue("30s") Duration idleReadTimeout) {

    public record Upstream(URI url) {
    }
}
