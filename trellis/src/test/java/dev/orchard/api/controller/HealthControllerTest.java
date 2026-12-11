package dev.orchard.api.controller;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.nursery.ProviderInstanceRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HealthControllerTest {

    private final ProviderInstanceRegistry registry = mock(ProviderInstanceRegistry.class);
    @SuppressWarnings("unchecked")
    private final HealthController controller =
        new HealthController(registry, mock(ObjectProvider.class, inv -> null));

    private final ProviderInstance instance =
        ProviderInstance.create("qemu-local", ProviderType.QEMU_LOCAL, Map.of()).withDefault(true);

    private void defaultAvailable(boolean available) {
        GroveProvider provider = mock(GroveProvider.class);
        when(provider.isAvailable()).thenReturn(available);
        when(registry.defaultInstance()).thenReturn(Optional.of(instance));
        when(registry.provider(instance.id())).thenReturn(provider);
    }

    @Test
    void ready_reportsTheDefaultInstanceIdAndName() {
        defaultAvailable(true);

        ResponseEntity<Map<String, Object>> response = controller.ready();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("status", "ready");
        assertThat(response.getBody().get("seedlingProvider")).isEqualTo(Map.of(
            "id", instance.id(), "name", "qemu-local", "available", true));
    }

    @Test
    void ready_withUnavailableDefault_is503WithIdNameAndAvailableFalse() {
        defaultAvailable(false);

        ResponseEntity<Map<String, Object>> response = controller.ready();

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).containsEntry("status", "not_ready");
        assertThat(response.getBody().get("seedlingProvider")).isEqualTo(Map.of(
            "id", instance.id(), "name", "qemu-local", "available", false));
    }

    @Test
    void ready_withoutDefault_is503WithoutSeedlingProvider() {
        when(registry.defaultInstance()).thenReturn(Optional.empty());

        ResponseEntity<Map<String, Object>> response = controller.ready();

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).isEqualTo(Map.of("status", "not_ready"));
    }
}
