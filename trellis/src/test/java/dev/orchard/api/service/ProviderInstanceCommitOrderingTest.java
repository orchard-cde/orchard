package dev.orchard.api.service;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.roots.repository.ProviderInstanceRepository;
import dev.orchard.trellis.OrchardApplication;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = OrchardApplication.class)
@ActiveProfiles("devserver")
class ProviderInstanceCommitOrderingTest {

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:orchard-provider-instance-ordering-" + System.nanoTime());
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("orchard.nursery.provider", () -> "none");
        registry.add("orchard.security.oauth2.enabled", () -> "false");
    }

    @Autowired private ProviderInstanceService service;
    @Autowired private ProviderInstanceRepository repository;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private ProviderInstanceRegistry registry;

    @Test
    void createIsVisibleInRegistryOnlyAfterOuterCommit() {
        UUID id = transactionTemplate.execute(status -> {
            ProviderInstance created = service.create(uniqueName(), "container", containerConfig());
            assertThat(registry.get(created.id()))
                .as("the registry may not see an instance before its transaction commits")
                .isEmpty();
            return created.id();
        });

        assertThat(registry.get(id)).isPresent();
    }

    @Test
    void rolledBackCreateNeverReachesRegistry() {
        UUID id = transactionTemplate.execute(status -> {
            UUID created = service.create(uniqueName(), "container", containerConfig()).id();
            status.setRollbackOnly();
            return created;
        });

        assertThat(id).isNotNull();
        assertThat(registry.get(id)).isEmpty();
        assertThat(repository.findById(id)).isEmpty();
    }

    @Test
    void deleteLeavesRegistryAfterCommit() {
        UUID id = service.create(uniqueName(), "container", containerConfig()).id();
        assertThat(registry.get(id)).isPresent();

        transactionTemplate.execute(status -> {
            service.delete(id);
            assertThat(registry.get(id))
                .as("the registry must keep the instance until the delete commits")
                .isPresent();
            return null;
        });

        assertThat(registry.get(id)).isEmpty();
        assertThat(repository.findById(id)).isEmpty();
    }

    private static String uniqueName() {
        return "ordering-" + UUID.randomUUID();
    }

    private static Map<String, Object> containerConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("workspaceRoot", "/tmp/plots");
        config.put("engineUrl", null);
        config.put("machineTypeMapping", Map.of("2", Map.of("memoryMb", "4096")));
        return config;
    }
}
