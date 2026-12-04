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
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    @Autowired
    private TransactionTemplate transactionTemplate;

    private static String uniqueName() {
        return "instance-" + UUID.randomUUID();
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
            UUID.randomUUID(), uniqueName(), ProviderType.AWS_EC2, config, false, 0L, nanos, nanos);

        repository.saveAndFlush(ProviderInstanceEntity.fromModel(saved));

        ProviderInstance loaded = repository.findById(saved.id()).orElseThrow().toModel();
        assertThat(loaded.name()).isEqualTo(saved.name());
        assertThat(loaded.type()).isEqualTo(ProviderType.AWS_EC2);
        assertThat(loaded.config()).isEqualTo(saved.config());
        assertThat(loaded.createdAt()).isEqualTo(saved.createdAt().truncatedTo(ChronoUnit.MICROS));
        assertThat(loaded.updatedAt()).isEqualTo(saved.updatedAt().truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void save_thenLoad_carriesIsDefaultAndVersion() {
        ProviderInstance created = ProviderInstance.create(uniqueName(), ProviderType.CONTAINER, Map.of())
            .withDefault(true);

        repository.saveAndFlush(ProviderInstanceEntity.fromModel(created));

        ProviderInstance loaded = repository.findById(created.id()).orElseThrow().toModel();
        assertThat(loaded.isDefault()).isTrue();
        assertThat(loaded.version()).isZero();
    }

    @Test
    void saveAndFlush_incrementsVersion() {
        ProviderInstance created = ProviderInstance.create(uniqueName(), ProviderType.CONTAINER, Map.of());
        ProviderInstanceEntity first = repository.saveAndFlush(ProviderInstanceEntity.fromModel(created));

        ProviderInstance renamed = first.toModel().withNameAndConfig(uniqueName(), Map.of("k", "v"));
        ProviderInstanceEntity second = repository.saveAndFlush(ProviderInstanceEntity.fromModel(renamed));

        assertThat(second.getVersion()).isEqualTo(first.getVersion() + 1);
        assertThat(repository.findById(created.id()).orElseThrow().toModel().version()).isEqualTo(1L);
    }

    @Test
    void demoteDefault_clearsEveryDefaultAndBumpsVersion() {
        ProviderInstance first = ProviderInstance.create(uniqueName(), ProviderType.CONTAINER, Map.of()).withDefault(true);
        ProviderInstance second = ProviderInstance.create(uniqueName(), ProviderType.CONTAINER, Map.of()).withDefault(true);
        ProviderInstance plain = ProviderInstance.create(uniqueName(), ProviderType.CONTAINER, Map.of());
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(first));
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(second));
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(plain));

        int demoted = transactionTemplate.execute(status -> repository.demoteDefault());

        assertThat(demoted).isGreaterThanOrEqualTo(2);
        assertThat(repository.findAll().stream().filter(ProviderInstanceEntity::isDefault).map(ProviderInstanceEntity::getId).toList()).isEmpty();
        for (ProviderInstance instance : List.of(first, second)) {
            ProviderInstance loaded = repository.findById(instance.id()).orElseThrow().toModel();
            assertThat(loaded.isDefault()).isFalse();
            assertThat(loaded.version()).isEqualTo(instance.version() + 1);
        }
        assertThat(repository.findById(plain.id()).orElseThrow().getVersion()).isEqualTo(plain.version());
    }

    @Test
    void findForUpdate_returnsTheRow() {
        ProviderInstance created = ProviderInstance.create(uniqueName(), ProviderType.CONTAINER, Map.of());
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(created));

        Optional<ProviderInstanceEntity> locked =
            transactionTemplate.execute(status -> repository.findForUpdate(created.id()));
        Optional<ProviderInstanceEntity> absent =
            transactionTemplate.execute(status -> repository.findForUpdate(UUID.randomUUID()));

        assertThat(locked).map(ProviderInstanceEntity::getName).contains(created.name());
        assertThat(absent).isEmpty();
    }

    @Test
    void findAllForUpdate_returnsEveryRow() {
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(
            ProviderInstance.create(uniqueName(), ProviderType.CONTAINER, Map.of())));
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(
            ProviderInstance.create(uniqueName(), ProviderType.CONTAINER, Map.of())));

        List<UUID> lockedIds = transactionTemplate.execute(status ->
            repository.findAllForUpdate().stream().map(ProviderInstanceEntity::getId).toList());

        assertThat(lockedIds).containsExactlyInAnyOrderElementsOf(
            repository.findAll().stream().map(ProviderInstanceEntity::getId).toList());
    }

    @Test
    void duplicateName_violatesUniqueConstraint() {
        String name = uniqueName();
        repository.saveAndFlush(ProviderInstanceEntity.fromModel(
            ProviderInstance.create(name, ProviderType.QEMU_LOCAL, Map.of())));

        assertThatThrownBy(() -> repository.saveAndFlush(ProviderInstanceEntity.fromModel(
            ProviderInstance.create(name, ProviderType.CONTAINER, Map.of()))))
            .isInstanceOf(DataIntegrityViolationException.class);
    }
}
