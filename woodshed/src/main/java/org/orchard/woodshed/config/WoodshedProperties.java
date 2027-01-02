package org.orchard.woodshed.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

@ConfigurationProperties("orchard.woodshed")
public record WoodshedProperties(
        @DefaultValue Storage storage,
        @DefaultValue Map<String, Upstream> upstreams,
        @DefaultValue("5s") Duration connectTimeout,
        @DefaultValue("30s") Duration idleReadTimeout,
        /** Entries per upstream cache (scopes and tokens). The least recently used is dropped past this. */
        @DefaultValue("256") int cacheEntries,
        /** The lifetime of a token that the upstream does not say how long it lasts. */
        @DefaultValue("60s") Duration tokenDefaultLifetime,
        /** The longest a token is kept, however long the upstream says it lasts. */
        @DefaultValue("24h") Duration tokenMaxLifetime,
        /** The largest token response that is read. */
        @DefaultValue("1MB") DataSize tokenMaxSize,
        /** Free space the store keeps. A blob that would leave less is proxied rather than stored. */
        @DefaultValue("1GB") DataSize minFreeSpace,
        /** How long a digest answers 500 after a response for it was cut off. */
        @DefaultValue("60s") Duration abortWindow,
        /** Digests remembered as unstorable. The least recently used is dropped past this. */
        @DefaultValue("1024") int writeFailureEntries,
        /** How long a digest that could not be written is proxied before the store is tried again. */
        @DefaultValue("1h") Duration writeFailureWindow,
        /** Bytes a blob or manifest download must bring in each 60 s window, or it is failed. */
        @DefaultValue("64KB") DataSize minimumProgress,
        /** The tail of a verified download that is held back until its digest has matched. Must be at least 1 byte. */
        @DefaultValue("64KB") DataSize holdBack,
        /** The size of each read and write when a blob is copied. */
        @DefaultValue("64KB") DataSize chunkSize) {

    public WoodshedProperties {
        check("cache-entries", Rule.AT_LEAST_ONE, cacheEntries);
        check("token-default-lifetime", Rule.POSITIVE, tokenDefaultLifetime.toNanos());
        check("token-max-lifetime", Rule.POSITIVE, tokenMaxLifetime.toNanos());
        check("token-max-size", Rule.AT_LEAST_ONE, tokenMaxSize.toBytes());
        check("min-free-space", Rule.NON_NEGATIVE, minFreeSpace.toBytes());
        check("abort-window", Rule.POSITIVE, abortWindow.toNanos());
        check("write-failure-entries", Rule.AT_LEAST_ONE, writeFailureEntries);
        check("write-failure-window", Rule.POSITIVE, writeFailureWindow.toNanos());
        check("minimum-progress", Rule.AT_LEAST_ONE, minimumProgress.toBytes());
        check("hold-back", Rule.AT_LEAST_ONE, holdBack.toBytes());
        check("chunk-size", Rule.AT_LEAST_ONE, chunkSize.toBytes());
        if (holdBack.toBytes() + chunkSize.toBytes() > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("orchard.woodshed.hold-back and chunk-size together must fit in a byte array");
        }
    }

    /** The bound a setting must meet. */
    private enum Rule { AT_LEAST_ONE, POSITIVE, NON_NEGATIVE }

    private static void check(String property, Rule rule, long value) {
        boolean met = switch (rule) {
            case AT_LEAST_ONE -> value >= 1;
            case POSITIVE -> value > 0;
            case NON_NEGATIVE -> value >= 0;
        };
        if (!met) {
            String bound = switch (rule) {
                case AT_LEAST_ONE -> "must be at least 1";
                case POSITIVE -> "must be positive";
                case NON_NEGATIVE -> "must not be negative";
            };
            throw new IllegalArgumentException("orchard.woodshed." + property + " " + bound);
        }
    }

    public record Storage(@DefaultValue("file") StorageType type, @DefaultValue FileStorage file) {
    }

    /** Where blobs and manifests are kept. A value with no implementation fails startup. */
    public enum StorageType { FILE }

    public record FileStorage(Path basePath) {
    }

    public record Upstream(URI url) {
    }
}
