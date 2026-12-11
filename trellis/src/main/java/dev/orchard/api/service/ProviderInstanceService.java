package dev.orchard.api.service;

import dev.orchard.api.event.ProviderInstanceChangedEvent;
import dev.orchard.core.model.GroveState;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfiguration;
import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.roots.entity.GroveEntity;
import dev.orchard.roots.entity.ProviderInstanceEntity;
import dev.orchard.roots.repository.GroveRepository;
import dev.orchard.roots.repository.ProviderInstanceRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Manages runtime provider instances. The repository is the source of truth; the registry
 * mirrors it, updated after the owning transaction commits, except {@code resolveForPlant}, which
 * refreshes the locked instance before the plant uses it.
 */
@Service
public class ProviderInstanceService {

    private final ProviderInstanceRepository repository;
    private final ProviderInstanceRegistry registry;
    private final GroveRepository groveRepository;
    private final ApplicationEventPublisher eventPublisher;

    public ProviderInstanceService(ProviderInstanceRepository repository, ProviderInstanceRegistry registry,
                                   GroveRepository groveRepository, ApplicationEventPublisher eventPublisher) {
        this.repository = repository;
        this.registry = registry;
        this.groveRepository = groveRepository;
        this.eventPublisher = eventPublisher;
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

    /**
     * Resolves the instance a grove is planted on, locks its row and refreshes the registry from it.
     * Blank selects the default instance; otherwise a name, else an id.
     *
     * @throws IllegalStateException if blank and no instance is the default
     * @throws NoSuchElementException if no instance has that name or id
     */
    @Transactional
    public ProviderInstance resolveForPlant(String provider) {
        UUID id = resolve(provider).id();
        ProviderInstance locked = findForUpdate(id).toModel();
        registry.put(locked);
        return locked;
    }

    private ProviderInstance resolve(String value) {
        if (value == null || value.isBlank()) {
            return registry.defaultInstance()
                .orElseThrow(() -> new IllegalStateException("no default provider instance"));
        }
        return registry.all().stream()
            .filter(instance -> instance.name().equals(value))
            .findFirst()
            .or(() -> byId(value))
            .orElseThrow(() -> new NoSuchElementException("provider instance '" + value + "' not found"));
    }

    private Optional<ProviderInstance> byId(String value) {
        try {
            return registry.get(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    @Transactional
    public ProviderInstance create(String name, String typeId, Map<String, Object> config) {
        ProviderType type = ProviderType.fromId(typeId);
        ProviderConfigurations.bind(type, config);
        ProviderInstance instance = ProviderInstance.create(name, type, config);
        save(ProviderInstanceEntity.fromModel(instance), name);
        afterCommit(() -> registry.put(instance));
        return instance;
    }

    @Transactional
    public ProviderInstance update(UUID id, String name, String typeId, Map<String, Object> config) {
        ProviderInstanceEntity entity = findForUpdate(id);
        ProviderInstance existing = entity.toModel();
        if (ProviderType.fromId(typeId) != existing.type()) {
            throw new IllegalArgumentException("type is immutable; create a new instance");
        }
        ProviderConfiguration<?> bound = ProviderConfigurations.bind(existing.type(), config);
        Map<String, Object> was = ProviderConfigurations.bind(existing.type(), existing.config()).relocatingFields();
        Map<String, Object> now = bound.relocatingFields();
        Optional<String> relocated = was.keySet().stream()
            .filter(field -> !Objects.equals(was.get(field), now.get(field)))
            .findFirst();
        if (relocated.isPresent() && liveGroveCount(id) > 0) {
            throw new IllegalStateException(relocated.get() + " cannot change while the instance owns groves");
        }
        entity.reconfigure(name, config, Instant.now());
        save(entity, name);
        ProviderInstance updated = entity.toModel();
        afterCommit(() -> {
            registry.put(updated);
            eventPublisher.publishEvent(new ProviderInstanceChangedEvent(id));
        });
        return updated;
    }

    /**
     * Makes the instance the default and demotes the previous one; publishes no change event. Locks
     * every instance row first: a concurrent set-default that locked only its target would demote
     * from a snapshot taken before this one commits and leave two defaults.
     */
    @Transactional
    public ProviderInstance setDefault(UUID id) {
        List<ProviderInstanceEntity> all = repository.findAllForUpdate();
        ProviderInstanceEntity locked = all.stream()
            .filter(entity -> entity.getId().equals(id))
            .findFirst()
            .orElseThrow(() -> notFound(id));
        if (locked.isDefault()) {
            return locked.toModel();
        }
        List<UUID> previousDefaults = all.stream()
            .filter(ProviderInstanceEntity::isDefault)
            .map(ProviderInstanceEntity::getId)
            .toList();
        repository.demoteDefault();
        ProviderInstanceEntity target = find(id);
        target.markDefault();
        repository.saveAndFlush(target);
        ProviderInstance promoted = target.toModel();
        Stream<ProviderInstance> demoted = previousDefaults.stream()
            .flatMap(previous -> repository.findById(previous).stream())
            .map(ProviderInstanceEntity::toModel);
        List<ProviderInstance> changed = Stream.concat(Stream.of(promoted), demoted).toList();
        afterCommit(() -> registry.putAll(changed));
        return promoted;
    }

    @Transactional
    public void delete(UUID id) {
        ProviderInstanceEntity entity = findForUpdate(id);
        if (entity.isDefault()) {
            throw new IllegalStateException("provider instance is the default; make another instance the default first");
        }
        long live = liveGroveCount(id);
        if (live > 0) {
            throw new IllegalStateException("provider instance owns " + live + " grove(s) that are not CLEARED");
        }
        repository.delete(entity);
        afterCommit(() -> registry.remove(id));
    }

    private long liveGroveCount(UUID id) {
        return groveRepository.findByStateNot(GroveState.CLEARED).stream()
            .map(GroveEntity::plot)
            .filter(plot -> plot != null && id.equals(plot.providerId()))
            .count();
    }

    private void save(ProviderInstanceEntity entity, String name) {
        try {
            repository.saveAndFlush(entity);
        } catch (DataIntegrityViolationException e) {
            throw new IllegalStateException("provider instance name '" + name + "' already exists");
        }
    }

    private void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private ProviderInstanceEntity find(UUID id) {
        return repository.findById(id).orElseThrow(() -> notFound(id));
    }

    private ProviderInstanceEntity findForUpdate(UUID id) {
        return repository.findForUpdate(id).orElseThrow(() -> notFound(id));
    }

    private static NoSuchElementException notFound(UUID id) {
        return new NoSuchElementException("provider instance " + id + " not found");
    }
}
