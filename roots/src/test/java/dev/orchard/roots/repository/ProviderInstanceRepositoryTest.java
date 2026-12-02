package dev.orchard.roots.repository;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.roots.entity.ProviderInstanceEntity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(properties = {
    "spring.jpa.hibernate.ddl-auto=validate",
    "spring.flyway.enabled=true",
    "spring.flyway.locations=classpath:db/migration"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ProviderInstanceRepositoryTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private ProviderInstanceRepository repository;

    private static String uniqueName() {
        return "instance-" + UUID.randomUUID();
    }

    private static ProviderInstance instance(String name, ProviderType type, Map<String, Object> config) {
        return ProviderInstance.create(name, type, config);
    }

    @Test
    void saveAndLoad_roundTripsNestedConfigWithNull() {
        Map<String, Object> config = new HashMap<>();
        config.put("region", "us-east-1");
        config.put("port", 22);
        config.put("tags", List.of("a", "b"));
        config.put("nested", Map.of("key", "value"));
        config.put("absent", null);
        Instant nanos = Instant.parse("2026-01-01T00:00:00.123456400Z");
        ProviderInstance saved = new ProviderInstance(
            UUID.randomUUID(), uniqueName(), ProviderType.AWS_EC2, config, nanos, nanos);

        repository.saveAndFlush(ProviderInstanceEntity.fromModel(saved));

        ProviderInstance loaded = repository.findById(saved.id()).orElseThrow().toModel();
        assertThat(loaded.name()).isEqualTo(saved.name());
        assertThat(loaded.type()).isEqualTo(ProviderType.AWS_EC2);
        assertThat(loaded.config()).isEqualTo(saved.config());
        assertThat(loaded.config()).containsEntry("absent", null);
        assertThat(loaded.createdAt()).isEqualTo(saved.createdAt().truncatedTo(ChronoUnit.MICROS));
        assertThat(loaded.updatedAt()).isEqualTo(saved.updatedAt().truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void existsByName_trueAndFalse() {
        String name = uniqueName();
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(
            instance(name, ProviderType.QEMU_LOCAL, Map.of())));

        assertThat(repository.existsByName(name)).isTrue();
        assertThat(repository.existsByName(uniqueName())).isFalse();
    }

    @Test
    void existsByNameAndIdNot_excludesSelf() {
        ProviderInstance first = instance(uniqueName(), ProviderType.QEMU_LOCAL, Map.of());
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(first));

        assertThat(repository.existsByNameAndIdNot(first.name(), first.id())).isFalse();
        assertThat(repository.existsByNameAndIdNot(first.name(), UUID.randomUUID())).isTrue();
    }

    @Test
    void duplicateName_violatesUniqueConstraint() {
        String name = uniqueName();
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(
            instance(name, ProviderType.QEMU_LOCAL, Map.of())));

        assertThatThrownBy(() -> repository.saveAndFlush(ProviderInstanceEntity.fromModel(
            instance(name, ProviderType.CONTAINER, Map.of()))))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void findByType_filters() {
        ProviderInstance aws = instance(uniqueName(), ProviderType.AWS_EC2, Map.of());
        ProviderInstance azure = instance(uniqueName(), ProviderType.AZURE_VM, Map.of());
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(aws));
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(azure));

        List<ProviderInstanceEntity> found = repository.findByType(ProviderType.AZURE_VM);

        assertThat(found).extracting(ProviderInstanceEntity::getId).contains(azure.id());
        assertThat(found).extracting(ProviderInstanceEntity::getId).doesNotContain(aws.id());
        assertThat(found).allMatch(e -> e.getType() == ProviderType.AZURE_VM);
    }
}
