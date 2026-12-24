package dev.orchard.api.dto;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Route info the SSH gateway needs to reach a grove, sent as one flat JSON object: these components,
 * then the {@code kind} of the {@link RouteConnectionDetails} and its fields.
 */
public record GatewayGroveResponse(
    UUID groveId,
    UUID cultivatorId,
    String state,
    @JsonIgnore RouteConnectionDetails details
) {

    @JsonAnyGetter
    Map<String, Object> flatDetails() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("kind", details.kind());
        flat.putAll(details.fields());
        return flat;
    }
}
