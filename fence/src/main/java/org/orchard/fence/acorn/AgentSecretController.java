package org.orchard.fence.acorn;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
public final class AgentSecretController {

    public record VerifyRequest(UUID groveId, String secret) {}

    private final AgentSecretService service;

    public AgentSecretController(AgentSecretService service) {
        this.service = service;
    }

    @PutMapping("/acorn/groves/{groveId}/secret")
    public Map<String, String> issue(@PathVariable UUID groveId) {
        return Map.of("secret", service.issue(groveId));
    }

    @DeleteMapping("/acorn/groves/{groveId}/secret")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable UUID groveId) {
        service.revoke(groveId);
    }

    @PostMapping("/acorn/verify")
    public ResponseEntity<Void> verify(@RequestBody VerifyRequest request) {
        if (request.groveId() == null || !service.verify(request.groveId(), request.secret())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.noContent().build();
    }
}
