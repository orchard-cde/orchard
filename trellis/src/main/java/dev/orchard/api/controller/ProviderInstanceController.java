package dev.orchard.api.controller;

import dev.orchard.api.dto.ProviderInstanceRequest;
import dev.orchard.api.dto.ProviderInstanceResponse;
import dev.orchard.api.service.ProviderInstanceService;
import dev.orchard.core.model.ProviderInstance;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/nursery/providers")
public class ProviderInstanceController {

    private final ProviderInstanceService service;

    public ProviderInstanceController(ProviderInstanceService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<List<ProviderInstanceResponse>> list(HttpServletRequest request) {
        if (request.getAttribute("cultivatorId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(service.list().stream().map(ProviderInstanceResponse::fromModel).toList());
    }

    @GetMapping("/{id}")
    public ResponseEntity<ProviderInstanceResponse> get(HttpServletRequest request, @PathVariable UUID id) {
        if (request.getAttribute("cultivatorId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(ProviderInstanceResponse.fromModel(service.get(id)));
    }

    @PostMapping
    public ResponseEntity<ProviderInstanceResponse> create(
            HttpServletRequest request, @Valid @RequestBody ProviderInstanceRequest body) {
        if (request.getAttribute("cultivatorId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        ProviderInstance created = service.create(body.name(), body.type(), body.config());
        return ResponseEntity.created(URI.create("/api/nursery/providers/" + created.id()))
            .body(ProviderInstanceResponse.fromModel(created));
    }

    @PutMapping("/{id}")
    public ResponseEntity<ProviderInstanceResponse> update(
            HttpServletRequest request, @PathVariable UUID id, @Valid @RequestBody ProviderInstanceRequest body) {
        if (request.getAttribute("cultivatorId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(ProviderInstanceResponse.fromModel(
            service.update(id, body.name(), body.type(), body.config())));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(HttpServletRequest request, @PathVariable UUID id) {
        if (request.getAttribute("cultivatorId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        service.delete(id);
        return ResponseEntity.noContent().build();
    }
}
