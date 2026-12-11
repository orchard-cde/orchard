package dev.orchard.api.controller;

import dev.orchard.api.dto.CreateGroveRequest;
import dev.orchard.api.dto.GroveResponse;
import dev.orchard.api.service.GatewayGroveService;
import dev.orchard.api.service.GroveService;
import dev.orchard.api.service.SecretService;
import dev.orchard.core.model.ContainerPlot;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.Grove;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.Seed;
import dev.orchard.core.model.VmPlot;
import dev.orchard.nursery.ProviderInstanceRegistry;
import jakarta.servlet.http.HttpServletRequest;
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
            id -> registry.get(id).map(ProviderInstance::name));
    }

    private static Seed primarySeed(Grove grove) {
        Fruit f = grove.primaryFruit();
        return f == null ? null : f.seed();
    }

    @PostMapping
    public ResponseEntity<GroveResponse> plantGrove(
            HttpServletRequest request,
            @Valid @RequestBody CreateGroveRequest groveRequest) {
        UUID cultivatorId = (UUID) request.getAttribute("cultivatorId");
        if (cultivatorId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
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
            HttpServletRequest request,
            @RequestParam(defaultValue = "false") boolean all) {
        UUID cultivatorId = (UUID) request.getAttribute("cultivatorId");
        if (cultivatorId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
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
     * Returns an SSH config block for connecting to the grove's VM plot.
     * This is consumed by the VS Code extension to set up Remote-SSH connections.
     */
    @GetMapping(value = "/{groveId}/ssh-config", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> getSshConfig(@PathVariable UUID groveId) {
        return groveService.getGrove(groveId)
            .map(grove -> {
                if (grove.plot() instanceof ContainerPlot) {
                    throw new IllegalStateException("grove is not SSH-reachable");
                }
                VmPlot vm = grove.sshReachableVm().orElse(null);
                if (vm == null) {
                    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body("Grove plot is not ready yet");
                }

                String hostName = "orchard-" + grove.name().replaceAll("[^a-zA-Z0-9-]", "-");
                String identityFileLine = registry.provider(vm.providerId()).sshKeyPath()
                    .map(key -> "  IdentityFile " + key + "\n")
                    .orElse("");
                String sshConfig = String.format("""
                    # Orchard Grove: %s
                    Host %s
                      HostName %s
                      Port %d
                      User cultivator
                    %s  StrictHostKeyChecking no
                      UserKnownHostsFile /dev/null
                      ForwardAgent yes
                    """,
                    grove.name(),
                    hostName,
                    vm.host(),
                    vm.sshPort(),
                    identityFileLine
                );

                return ResponseEntity.ok(sshConfig);
            })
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
