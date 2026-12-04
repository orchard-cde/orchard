package dev.orchard.core.model;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A configured instance of a {@link ProviderType}, managed at runtime. The config is a deep,
 * unmodifiable, null-preserving copy of the map it was built from.
 */
public record ProviderInstance(
    UUID id,
    String name,
    ProviderType type,
    Map<String, Object> config,
    boolean isDefault,
    long version,
    Instant createdAt,
    Instant updatedAt
) {

    public ProviderInstance {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(config, "config");
        config = deepCopy(config);
    }

    public static ProviderInstance create(String name, ProviderType type, Map<String, Object> config) {
        Instant now = Instant.now();
        return new ProviderInstance(UUID.randomUUID(), name, type, config, false, 0L, now, now);
    }

    public ProviderInstance withNameAndConfig(String name, Map<String, Object> config) {
        return new ProviderInstance(id, name, type, config, isDefault, version, createdAt, Instant.now());
    }

    public ProviderInstance withDefault(boolean isDefault) {
        return new ProviderInstance(id, name, type, config, isDefault, version, createdAt, updatedAt);
    }

    public ProviderInstance withVersion(long version) {
        return new ProviderInstance(id, name, type, config, isDefault, version, createdAt, updatedAt);
    }

    private static Map<String, Object> deepCopy(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(key, copyValue(value)));
        return Collections.unmodifiableMap(copy);
    }

    @SuppressWarnings("unchecked")
    private static Object copyValue(Object value) {
        return value instanceof Map<?, ?> map ? deepCopy((Map<String, Object>) map) : value;
    }
}
