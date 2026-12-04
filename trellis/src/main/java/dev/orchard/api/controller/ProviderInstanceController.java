package dev.orchard.api.controller;

import dev.orchard.api.dto.ProviderInstanceRequest;
import dev.orchard.api.dto.ProviderInstanceResponse;
import dev.orchard.api.service.ProviderInstanceService;
import dev.orchard.core.model.ProviderInstance;
import jakarta.validation.Valid;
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
    public List<ProviderInstanceResponse> list() {
        return service.list().stream().map(ProviderInstanceResponse::fromModel).toList();
    }

    @GetMapping("/{id}")
    public ProviderInstanceResponse get(@PathVariable UUID id) {
        return ProviderInstanceResponse.fromModel(service.get(id));
    }

    @PostMapping
    public ResponseEntity<ProviderInstanceResponse> create(@Valid @RequestBody ProviderInstanceRequest body) {
        ProviderInstance created = service.create(body.name(), body.type(), body.config());
        return ResponseEntity.created(URI.create("/api/nursery/providers/" + created.id()))
            .body(ProviderInstanceResponse.fromModel(created));
    }

    @PutMapping("/{id}")
    public ProviderInstanceResponse update(@PathVariable UUID id, @Valid @RequestBody ProviderInstanceRequest body) {
        return ProviderInstanceResponse.fromModel(service.update(id, body.name(), body.type(), body.config()));
    }

    @PutMapping("/{id}/default")
    public ProviderInstanceResponse setDefault(@PathVariable UUID id) {
        return ProviderInstanceResponse.fromModel(service.setDefault(id));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        service.delete(id);
        return ResponseEntity.noContent().build();
    }
}
