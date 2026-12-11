package dev.orchard.api.dto;

import dev.orchard.core.model.ProviderInstance;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record ProviderInstanceResponse(
    UUID id, String type, String name, Map<String, Object> config, boolean isDefault, long version,
    Instant createdAt, Instant updatedAt) {

    public static ProviderInstanceResponse fromModel(ProviderInstance instance) {
        return new ProviderInstanceResponse(instance.id(), instance.type().id(), instance.name(),
            instance.config(), instance.isDefault(), instance.version(), instance.createdAt(), instance.updatedAt());
    }
}
