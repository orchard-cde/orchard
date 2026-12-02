package dev.orchard.api.service;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.roots.entity.ProviderInstanceEntity;
import dev.orchard.roots.repository.ProviderInstanceRepository;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * Manages runtime provider instances (#170). The repository is the source of truth; the registry
 * mirrors it, updated only after the owning transaction commits.
 */
@Service
public class ProviderInstanceService {

    private final ProviderInstanceRepository repository;
    private final ProviderInstanceRegistry registry;

    public ProviderInstanceService(ProviderInstanceRepository repository, ProviderInstanceRegistry registry) {
        this.repository = repository;
        this.registry = registry;
    }

    @Transactional(readOnly = true)
    public List<ProviderInstance> list() {
        return repository.findAll().stream()
            .map(ProviderInstanceEntity::toModel)
            .sorted(Comparator.comparing(ProviderInstance::name))
            .toList();
    }

    @Transactional(readOnly = true)
    public ProviderInstance get(UUID id) {
        return find(id).toModel();
    }

    @Transactional
    public ProviderInstance create(String name, String typeId, Map<String, Object> config) {
        ProviderType type = ProviderType.fromId(typeId);
        ProviderConfigurations.bind(type, config);
        if (repository.existsByName(name)) {
            throw duplicateName(name);
        }
        return saveAndRegister(ProviderInstance.create(name, type, config));
    }

    @Transactional
    public ProviderInstance update(UUID id, String name, String typeId, Map<String, Object> config) {
        ProviderInstance existing = find(id).toModel();
        if (ProviderType.fromId(typeId) != existing.type()) {
            throw new IllegalArgumentException("type is immutable; create a new instance");
        }
        ProviderConfigurations.bind(existing.type(), config);
        if (repository.existsByNameAndIdNot(name, id)) {
            throw duplicateName(name);
        }
        return saveAndRegister(existing.withNameAndConfig(name, config));
    }

    @Transactional
    public void delete(UUID id) {
        repository.delete(find(id));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                registry.remove(id);
            }
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        for (ProviderInstanceEntity entity : repository.findAll()) {
            registry.put(entity.toModel());
        }
    }

    private ProviderInstance saveAndRegister(ProviderInstance instance) {
        try {
            repository.saveAndFlush(ProviderInstanceEntity.fromModel(instance));
        } catch (DataIntegrityViolationException e) {
            throw duplicateName(instance.name());
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                registry.put(instance);
            }
        });
        return instance;
    }

    private ProviderInstanceEntity find(UUID id) {
        return repository.findById(id)
            .orElseThrow(() -> new NoSuchElementException("provider instance " + id + " not found"));
    }

    private static IllegalStateException duplicateName(String name) {
        return new IllegalStateException("provider instance name '" + name + "' already exists");
    }
}
