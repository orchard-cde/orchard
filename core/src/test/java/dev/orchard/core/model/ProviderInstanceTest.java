package dev.orchard.core.model;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderInstanceTest {

    private static Map<String, Object> nestedConfig(Map<String, Object> mapping) {
        Map<String, Object> config = new HashMap<>();
        config.put("region", "us-east-1");
        config.put("machineTypeMapping", mapping);
        return config;
    }

    @Test
    void create_assignsIdAndTimestamps() {
        Instant before = Instant.now();

        ProviderInstance instance = ProviderInstance.create("prod", ProviderType.AWS_EC2, Map.of());

        assertThat(instance.id()).isNotNull();
        assertThat(instance.name()).isEqualTo("prod");
        assertThat(instance.type()).isEqualTo(ProviderType.AWS_EC2);
        assertThat(instance.createdAt()).isBetween(before, Instant.now());
        assertThat(instance.updatedAt()).isEqualTo(instance.createdAt());
        assertThat(instance.isDefault()).isFalse();
        assertThat(instance.version()).isZero();
    }

    @Test
    void create_deepCopiesNestedMap() {
        Map<String, Object> mapping = new HashMap<>();
        mapping.put("small", "t3.small");
        ProviderInstance instance = ProviderInstance.create("prod", ProviderType.AWS_EC2, nestedConfig(mapping));

        mapping.put("small", "changed");
        mapping.put("large", "t3.large");

        assertThat(instance.config()).containsEntry("machineTypeMapping", Map.of("small", "t3.small"));
    }

    @Test
    void config_isUnmodifiableAtEveryLevel() {
        ProviderInstance instance = ProviderInstance.create("prod", ProviderType.AWS_EC2,
            nestedConfig(new HashMap<>(Map.of("small", "t3.small"))));

        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) instance.config().get("machineTypeMapping");

        assertThatThrownBy(() -> instance.config().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> nested.put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void create_preservesNullLeaf() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("sshKeyPath", null);

        ProviderInstance instance = ProviderInstance.create("local", ProviderType.QEMU_LOCAL, config);

        assertThat(instance.config()).containsEntry("sshKeyPath", null);
    }

    @Test
    void withNameAndConfig_bumpsUpdatedAtKeepsIdAndCreatedAt() {
        ProviderInstance original = new ProviderInstance(UUID.randomUUID(), "prod", ProviderType.AWS_EC2,
            Map.of("region", "us-east-1"), true, 7L, Instant.EPOCH, Instant.EPOCH);

        ProviderInstance updated = original.withNameAndConfig("prod-2", Map.of("region", "eu-west-1"));

        assertThat(updated.id()).isEqualTo(original.id());
        assertThat(updated.createdAt()).isEqualTo(original.createdAt());
        assertThat(updated.type()).isEqualTo(original.type());
        assertThat(updated.updatedAt()).isAfter(original.updatedAt());
        assertThat(updated.name()).isEqualTo("prod-2");
        assertThat(updated.config()).containsEntry("region", "eu-west-1");
        assertThat(updated.isDefault()).isTrue();
        assertThat(updated.version()).isEqualTo(7L);
    }

    @Test
    void withDefaultAndWithVersion_changeOnlyTheirFieldAndKeepUpdatedAt() {
        ProviderInstance original = ProviderInstance.create("prod", ProviderType.AWS_EC2, Map.of("region", "r"));

        ProviderInstance flagged = original.withDefault(true);
        ProviderInstance versioned = original.withVersion(5L);

        assertThat(flagged).isEqualTo(new ProviderInstance(original.id(), "prod", ProviderType.AWS_EC2,
            Map.of("region", "r"), true, 0L, original.createdAt(), original.updatedAt()));
        assertThat(versioned).isEqualTo(new ProviderInstance(original.id(), "prod", ProviderType.AWS_EC2,
            Map.of("region", "r"), false, 5L, original.createdAt(), original.updatedAt()));
    }

    @Test
    void constructor_rejectsNulls() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        Map<String, Object> config = Map.of();

        assertThatThrownBy(() -> new ProviderInstance(null, "n", ProviderType.CONTAINER, config, false, 0L, now, now))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ProviderInstance(id, null, ProviderType.CONTAINER, config, false, 0L, now, now))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ProviderInstance(id, "n", null, config, false, 0L, now, now))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ProviderInstance(id, "n", ProviderType.CONTAINER, null, false, 0L, now, now))
            .isInstanceOf(NullPointerException.class);
    }
}
