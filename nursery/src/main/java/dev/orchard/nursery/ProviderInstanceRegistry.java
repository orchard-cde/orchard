package dev.orchard.nursery;

import dev.orchard.core.model.ProviderInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Registry of runtime-managed provider instances (#170), keyed by instance id. Each instance's
 * {@link GroveProvider} is built on first use and closed when the instance is replaced or removed.
 */
public class ProviderInstanceRegistry implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ProviderInstanceRegistry.class);

    private final ProviderFactory factory;
    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();

    public ProviderInstanceRegistry(ProviderFactory factory) {
        this.factory = factory;
    }

    /** Registers or replaces an instance; a provider built for the previous version is closed. */
    public void put(ProviderInstance instance) {
        AtomicReference<GroveProvider> displaced = new AtomicReference<>();
        entries.compute(instance.id(), (id, existing) -> {
            if (existing != null) {
                displaced.set(existing.provider);
            }
            return new Entry(instance);
        });
        log.info("Registered provider instance {} ({})", instance.name(), instance.type().id());
        closeQuietly(displaced.get(), instance.name());
    }

    /** Removes an instance and closes its provider, if one was built. */
    public boolean remove(UUID id) {
        AtomicReference<Entry> removed = new AtomicReference<>();
        entries.compute(id, (key, existing) -> {
            removed.set(existing);
            return null;
        });
        Entry entry = removed.get();
        if (entry == null) {
            return false;
        }
        log.info("Removed provider instance {}", entry.instance.name());
        closeQuietly(entry.provider, entry.instance.name());
        return true;
    }

    public Optional<ProviderInstance> get(UUID id) {
        return Optional.ofNullable(entries.get(id)).map(entry -> entry.instance);
    }

    public List<ProviderInstance> all() {
        return entries.values().stream().map(entry -> entry.instance).toList();
    }

    /**
     * Returns the instance's provider, building it on first use; concurrent callers share one build.
     *
     * @throws IllegalStateException if no instance with the given id is registered
     */
    public GroveProvider provider(UUID id) {
        Entry entry = entries.compute(id, (key, existing) -> {
            if (existing != null && existing.provider == null) {
                existing.provider = factory.build(existing.instance);
            }
            return existing;
        });
        if (entry == null) {
            throw new IllegalStateException("Provider instance '" + id + "' is not registered");
        }
        return entry.provider;
    }

    /** Closes every built provider that holds resources, logging and continuing past failures. */
    @Override
    public void close() {
        for (Entry entry : entries.values()) {
            closeQuietly(entry.provider, entry.instance.name());
        }
    }

    private static void closeQuietly(GroveProvider provider, String instanceName) {
        if (provider instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                log.warn("Failed to close provider for instance {}", instanceName, e);
            }
        }
    }

    private static final class Entry {
        private final ProviderInstance instance;
        private GroveProvider provider;

        private Entry(ProviderInstance instance) {
            this.instance = instance;
        }
    }
}
