package org.orchard.api.controller;

import org.orchard.api.dto.AuthorizeOwnerRequest;
import org.orchard.api.dto.GatewayKeyResponse;
import org.orchard.api.service.GatewayGroveService;
import org.orchard.core.model.GatewayRoute;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Internal API consumed by the SSH gateway (org.orchard.gateway). Protected by
 * the standard oauth2ResourceServer chain — the gateway authenticates with a
 * client_credentials service token (see SecurityConfig).
 */
@RestController
@RequestMapping("/api/gateway")
public class GatewayGroveController {

    private final GatewayGroveService gatewayGroveService;

    public GatewayGroveController(GatewayGroveService gatewayGroveService) {
        this.gatewayGroveService = gatewayGroveService;
    }

    /**
     * Routes a grove for the gateway. 200 route, 404 unknown grove, 409 when
     * the grove exists but its plot is not running (not routable).
     */
    @GetMapping("/groves/{groveId}")
    public ResponseEntity<GatewayRoute> resolveGrove(@PathVariable UUID groveId) {
        var route = gatewayGroveService.resolveRoute(groveId);
        if (route.isPresent()) {
            return ResponseEntity.ok(route.get());
        }
        return gatewayGroveService.exists(groveId)
            ? ResponseEntity.status(HttpStatus.CONFLICT).build()
            : ResponseEntity.notFound().build();
    }

    /**
     * Whether an acorn daemon may connect for this grove: 204 while it may,
     * 403 once it is clearing/cleared/orphaned, 404 when the grove is unknown.
     */
    @GetMapping("/groves/{groveId}/agent")
    public ResponseEntity<Void> agentAccess(@PathVariable UUID groveId) {
        return switch (gatewayGroveService.agentAccess(groveId)) {
            case ALLOWED -> ResponseEntity.noContent().build();
            case CLEARED -> ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            case UNKNOWN -> ResponseEntity.notFound().build();
        };
    }

    /** What the gateway reports about a grove's acorn daemon. */
    public record AgentConnection(boolean connected) {}

    /**
     * The gateway says whether the grove's acorn daemon is connected, on every change and as
     * a heartbeat: 204, or 404 when the grove is unknown.
     */
    @PutMapping("/groves/{groveId}/agent/connection")
    public ResponseEntity<Void> agentConnection(@PathVariable UUID groveId, @RequestBody AgentConnection connection) {
        return gatewayGroveService.reportAgentConnection(groveId, connection.connected())
            ? ResponseEntity.noContent().build()
            : ResponseEntity.notFound().build();
    }

    /** Registered SSH public keys for a cultivator, for gateway key matching. */
    @GetMapping("/cultivators/{cultivatorId}/keys")
    public ResponseEntity<List<GatewayKeyResponse>> listKeys(@PathVariable UUID cultivatorId) {
        return ResponseEntity.ok(gatewayGroveService.listKeys(cultivatorId));
    }

    /**
     * Owner-token auth: 200 route when the email owns a routable grove,
     * 404 unknown grove, 403 otherwise (unknown email, non-owner, or not ready).
     */
    @PostMapping("/authorize-owner")
    public ResponseEntity<GatewayRoute> authorizeOwner(@Valid @RequestBody AuthorizeOwnerRequest request) {
        var route = gatewayGroveService.authorizeOwner(request.groveId(), request.email());
        if (route.isPresent()) {
            return ResponseEntity.ok(route.get());
        }
        return gatewayGroveService.exists(request.groveId())
            ? ResponseEntity.status(HttpStatus.FORBIDDEN).build()
            : ResponseEntity.notFound().build();
    }
}
