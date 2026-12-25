package dev.orchard.gateway.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.orchard.core.model.RouteConnectionDetails;
import dev.orchard.core.model.RouteConnectionDetails.Kind;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.UUID;

/**
 * Route trellis returns for a routable grove. Mirrors trellis's GatewayGroveResponse: one flat JSON
 * object whose {@code kind} selects the {@link RouteConnectionDetails} its other fields bind to. A route
 * without a kind is a VM's; an unrecognised kind fails to parse. Unknown fields are ignored so a newer
 * trellis can add fields without breaking routing.
 */
@JsonDeserialize(using = GatewayRoute.Deserializer.class)
public record GatewayRoute(
    UUID groveId,
    UUID cultivatorId,
    String state,
    RouteConnectionDetails details
) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Header(UUID groveId, UUID cultivatorId, String state, Kind kind) {}

    static final class Deserializer extends ValueDeserializer<GatewayRoute> {

        @Override
        public GatewayRoute deserialize(JsonParser parser, DeserializationContext context) {
            JsonNode route = context.readTree(parser);
            Header header = context.readTreeAsValue(route, Header.class);
            Kind kind = header.kind() == null ? Kind.VM : header.kind();
            return new GatewayRoute(header.groveId(), header.cultivatorId(), header.state(),
                    context.readTreeAsValue(route, kind.type()));
        }
    }
}
