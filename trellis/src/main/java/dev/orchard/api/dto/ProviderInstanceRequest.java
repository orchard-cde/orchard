package dev.orchard.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.Map;

public record ProviderInstanceRequest(
    @NotBlank @Size(max = 255) String name,
    @NotBlank String type,
    @NotNull Map<String, Object> config) {
}
