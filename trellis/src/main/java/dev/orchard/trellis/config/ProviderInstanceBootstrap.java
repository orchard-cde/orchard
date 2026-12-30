package dev.orchard.trellis.config;

import dev.orchard.api.service.AcornProperties;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.nursery.container.ContainerConfig;
import dev.orchard.nursery.qemu.QemuConfig;
import dev.orchard.roots.entity.ProviderInstanceEntity;
import dev.orchard.roots.repository.ProviderInstanceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import static dev.orchard.nursery.ProviderConfigurations.toConfig;

/**
 * Seeds the two local provider instances into an empty table, then loads every row into the
 * registry. Runs before every other runner so that the reconciler finds each grove's provider.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ProviderInstanceBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ProviderInstanceBootstrap.class);

    private final ProviderInstanceRepository repository;
    private final ProviderInstanceRegistry registry;
    private final AcornProperties acorn;

    public ProviderInstanceBootstrap(ProviderInstanceRepository repository, ProviderInstanceRegistry registry,
                                     AcornProperties acorn) {
        this.repository = repository;
        this.registry = registry;
        this.acorn = acorn;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (repository.count() == 0) {
            seed(ProviderInstance.create("qemu-local", ProviderType.QEMU_LOCAL,
                toConfig(QemuConfig.platformDefaults())).withDefault(true));
            seed(ProviderInstance.create("container", ProviderType.CONTAINER,
                toConfig(ContainerConfig.defaults())));
        }
        boolean anyDefault = false;
        boolean anyContainer = false;
        for (ProviderInstanceEntity entity : repository.findAll()) {
            ProviderInstance instance = entity.toModel();
            anyDefault |= instance.isDefault();
            anyContainer |= instance.type() == ProviderType.CONTAINER;
            registry.put(instance);
        }
        if (!anyDefault) {
            log.warn("No default provider instance; planting without an explicit provider fails until one is set");
        }
        if (anyContainer && !acorn.isEnabled()) {
            log.warn("orchard.acorn.enabled is false (ORCHARD_ACORN_ENABLED): container groves have no shell "
                + "or exec until acorn is enabled");
        }
    }

    private void seed(ProviderInstance instance) {
        repository.save(ProviderInstanceEntity.fromModel(instance));
        log.info("Seeded provider instance {} ({}){}", instance.name(), instance.type().id(),
            instance.isDefault() ? " as the default" : "");
    }
}
