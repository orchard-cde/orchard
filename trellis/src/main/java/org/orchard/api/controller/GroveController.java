package org.orchard.api.controller;

import org.orchard.api.dto.CreateGroveRequest;
import org.orchard.api.dto.GroveResponse;
import org.orchard.api.service.GatewayGroveService;
import org.orchard.api.service.GroveService;
import org.orchard.api.service.SecretService;
import org.orchard.core.model.Fruit;
import org.orchard.core.model.Grove;
import org.orchard.core.model.ProviderInstance;
import org.orchard.core.model.Seed;
import org.orchard.nursery.ProviderInstanceRegistry;
import org.orchard.trellis.security.CurrentCultivator;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/groves")
public class GroveController {

    private final GroveService groveService;
    private final GatewayGroveService gatewayGroveService;
    private final SecretService secretService;
    private final ProviderInstanceRegistry registry;

    public GroveController(GroveService groveService, GatewayGroveService gatewayGroveService,
                           SecretService secretService, ProviderInstanceRegistry registry) {
        this.groveService = groveService;
        this.gatewayGroveService = gatewayGroveService;
        this.secretService = secretService;
        this.registry = registry;
    }

    private GroveResponse toResponse(Grove grove) {
        return GroveResponse.fromModel(
            grove,
            gatewayGroveService.connectionString(grove).orElse(null),
            secretService.missingFor(grove.cultivatorId(), primarySeed(grove)),
            id -> registry.get(id).map(ProviderInstance::name))
            .withAcorn(gatewayGroveService.acornHealth(grove));
    }

    private static Seed primarySeed(Grove grove) {
        Fruit f = grove.primaryFruit();
        return f == null ? null : f.seed();
    }

    @PostMapping
    public ResponseEntity<GroveResponse> plantGrove(
            @Valid @RequestBody CreateGroveRequest groveRequest,
            @CurrentCultivator UUID cultivatorId) {
        Grove grove = groveService.plantGrove(cultivatorId, groveRequest);
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .body(toResponse(grove));
    }

    @GetMapping("/{groveId}")
    public ResponseEntity<GroveResponse> getGrove(@PathVariable UUID groveId) {
        return groveService.getGrove(groveId)
            .map(grove -> ResponseEntity.ok(toResponse(grove)))
            .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping
    public ResponseEntity<List<GroveResponse>> listGroves(
            @RequestParam(defaultValue = "false") boolean all,
            @CurrentCultivator UUID cultivatorId) {
        List<GroveResponse> groves = groveService.getGrovesForCultivator(cultivatorId, all)
            .stream()
            .map(this::toResponse)
            .toList();
        return ResponseEntity.ok(groves);
    }

    @DeleteMapping("/{groveId}")
    public ResponseEntity<Void> clearGrove(@PathVariable UUID groveId) {
        groveService.clearGrove(groveId);
        return ResponseEntity.noContent().build();
    }

    /**
     * Returns an SSH config block that connects to the grove through the SSH gateway.
     * The VS Code extension uses it for Remote-SSH; container groves get shell and exec sessions only.
     */
    @GetMapping(value = "/{groveId}/ssh-config", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> getSshConfig(@PathVariable UUID groveId) {
        return groveService.getGrove(groveId)
            .map(grove -> gatewayGroveService.sshConfig(grove)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body("Grove plot is not ready yet")))
            .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{groveId}/actions/stop")
    public ResponseEntity<GroveResponse> stopGrove(@PathVariable UUID groveId) {
        return groveService.stopGrove(groveId)
            .map(grove -> ResponseEntity.ok(toResponse(grove)))
            .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{groveId}/actions/start")
    public ResponseEntity<GroveResponse> startGrove(@PathVariable UUID groveId) {
        return groveService.startGrove(groveId)
            .map(grove -> ResponseEntity.ok(toResponse(grove)))
            .orElse(ResponseEntity.notFound().build());
    }

}
