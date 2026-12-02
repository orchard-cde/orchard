package dev.orchard.trowel.command;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderOptionsTest {

    @Test
    void overlay_deepCopiesStoredBeforeApplyingChanges() {
        Map<String, Object> shape = new HashMap<>(Map.of("memoryMb", "4096"));
        Map<String, Object> mapping = new HashMap<>(Map.of("2", shape));
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("workspaceRoot", "/tmp/plots");
        stored.put("engineUrl", null);
        stored.put("machineTypeMapping", mapping);

        Map<String, Object> config = ProviderOptions.overlay(stored, Map.of("workspaceRoot", "/srv/plots"));
        shape.put("memoryMb", "1");
        mapping.put("4", Map.of("memoryMb", "8192"));
        stored.put("engineUrl", "tcp://h:2375");

        assertThat(config)
            .containsEntry("workspaceRoot", "/srv/plots")
            .containsEntry("engineUrl", null)
            .containsEntry("machineTypeMapping", Map.of("2", Map.of("memoryMb", "4096")));
    }
}
