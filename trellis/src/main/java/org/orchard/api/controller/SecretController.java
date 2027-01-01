package org.orchard.api.controller;

import org.orchard.api.dto.PutSecretRequest;
import org.orchard.api.dto.SecretResponse;
import org.orchard.api.service.SecretService;
import org.orchard.core.model.Secret;
import org.orchard.trellis.security.CurrentCultivator;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/secrets")
public class SecretController {

    private final SecretService service;

    public SecretController(SecretService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<List<SecretResponse>> listSecrets(@CurrentCultivator UUID cultivatorId) {
        List<SecretResponse> secrets = service.list(cultivatorId).stream()
            .map(SecretResponse::fromModel)
            .toList();
        return ResponseEntity.ok(secrets);
    }

    @PutMapping("/{name}")
    public ResponseEntity<SecretResponse> putSecret(
            @PathVariable String name,
            @Valid @RequestBody PutSecretRequest putRequest,
            @CurrentCultivator UUID cultivatorId) {
        SecretService.Stored stored = service.put(
            cultivatorId, name, putRequest.value().getBytes(StandardCharsets.UTF_8));
        HttpStatus status = stored.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(SecretResponse.fromModel(stored.secret()));
    }

    @DeleteMapping("/{name}")
    public ResponseEntity<Void> deleteSecret(
            @PathVariable String name,
            @CurrentCultivator UUID cultivatorId) {
        Secret.requireValidName(name);
        boolean deleted = service.delete(cultivatorId, name);
        return deleted ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }
}
