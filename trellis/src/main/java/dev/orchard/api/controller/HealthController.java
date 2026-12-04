package dev.orchard.api.controller;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.nursery.ProviderInstanceRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/health")
public class HealthController {

    private final ProviderInstanceRegistry registry;
    private final BuildProperties buildProperties;

    public HealthController(ProviderInstanceRegistry registry, ObjectProvider<BuildProperties> buildPropertiesProvider) {
        this.registry = registry;
        this.buildProperties = buildPropertiesProvider.getIfAvailable();
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> health() {
        var version = buildProperties != null ? buildProperties.getVersion() : "unknown";
        return ResponseEntity.ok(Map.of(
            "status", "healthy",
            "name", "Orchard",
            "version", version
        ));
    }

    @GetMapping("/ready")
    public ResponseEntity<Map<String, Object>> ready() {
        Optional<ProviderInstance> defaultInstance = registry.defaultInstance();
        if (defaultInstance.isEmpty()) {
            return ResponseEntity.status(503).body(Map.of("status", "not_ready"));
        }
        ProviderInstance instance = defaultInstance.get();
        boolean available = registry.provider(instance.id()).isAvailable();
        Map<String, Object> body = Map.of(
            "status", available ? "ready" : "not_ready",
            "seedlingProvider", Map.of(
                "id", instance.id(),
                "name", instance.name(),
                "available", available
            )
        );
        return ResponseEntity.status(available ? 200 : 503).body(body);
    }
}
