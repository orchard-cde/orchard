package dev.orchard.core.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/**
 * The route to a routable grove, as trellis sends it and the SSH gateway reads it. Unknown fields are
 * ignored, so a newer trellis can add fields without breaking routing.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GatewayRoute(UUID groveId, UUID cultivatorId, String state, RouteConnectionDetails details) {
}
