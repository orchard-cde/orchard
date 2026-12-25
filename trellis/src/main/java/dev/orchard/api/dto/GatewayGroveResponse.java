package dev.orchard.api.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import dev.orchard.core.model.RouteConnectionDetails;

import java.util.UUID;

/**
 * Route info the SSH gateway needs to reach a grove, sent as one flat JSON object: these components,
 * then the {@code kind} of the {@link RouteConnectionDetails} and its fields.
 */
public record GatewayGroveResponse(
    UUID groveId,
    UUID cultivatorId,
    String state,
    @JsonUnwrapped RouteConnectionDetails details
) {
}
