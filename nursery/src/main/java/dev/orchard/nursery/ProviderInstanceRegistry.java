package dev.orchard.nursery;

import dev.orchard.core.model.ProviderInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Registry of runtime-managed provider instances, keyed by instance id. Each instance's
 * {@link GroveProvider} is built on first use. A provider displaced by {@link #put} or
 * {@link #remove} stays usable for the close grace period so flows that resolved it can finish; it
 * is then closed: its executor stops accepting work, in-flight work finishes, and a provider that
 * holds a client releases it afterwards.
 */
public class ProviderInstanceRegistry implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ProviderInstanceRegistry.class);
    private static final Duration DEFAULT_CLOSE_GRACE = Duration.ofMinutes(10);

    private final ProviderFactory factory;
    private final Duration closeGrace;
    private final ScheduledExecutorService closer;
    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final Set<Entry> pendingCloses = ConcurrentHashMap.newKeySet();
    private final Object writeLock = new Object();

    public ProviderInstanceRegistry(ProviderFactory factory) {
        this(factory, DEFAULT_CLOSE_GRACE);
    }

    public ProviderInstanceRegistry(ProviderFactory factory, Duration closeGrace) {
        this(factory, closeGrace, Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("provider-closer").daemon().factory()));
    }

    public ProviderInstanceRegistry(ProviderFactory factory, Duration closeGrace, ScheduledExecutorService closer) {
        this.factory = factory;
        this.closeGrace = closeGrace;
        this.closer = closer;
    }

    /**
     * Registers or replaces an instance. An instance whose version is not higher than the registered
     * one's is ignored. An update that leaves the type, name and configuration unchanged keeps the built
     * provider; any other displaces it and it is closed after the grace period. An instance put as
     * the default becomes the default at once and demotes the previous default's entry in the same
     * call, keeping that entry's built provider; an unflagged put of the current default clears it.
     */
    public void put(ProviderInstance instance) {
        synchronized (writeLock) {
            putLocked(instance);
        }
    }

    /** Applies every put as one unit, so no other put can interleave between them. */
    public void putAll(List<ProviderInstance> instances) {
        synchronized (writeLock) {
            instances.forEach(this::putLocked);
        }
    }

    private void putLocked(ProviderInstance instance) {
        Entry existing = entries.get(instance.id());
        if (existing != null && instance.version() <= existing.instance.version()) {
            log.debug("Ignored stale provider instance {} at version {}", instance.name(), instance.version());
            return;
        }
        boolean unchanged = existing != null && existing.instance.type() == instance.type()
            && existing.instance.name().equals(instance.name())
            && Objects.equals(existing.instance.config(), instance.config());
        entries.put(instance.id(), new Entry(instance, unchanged ? existing.built : new BuiltProvider()));
        log.info("Registered provider instance {} ({})", instance.name(), instance.type().id());
        if (instance.isDefault()) {
            demoteOthers(instance.id());
        }
        if (existing != null && !unchanged) {
            scheduleClose(existing);
        }
    }

    private void demoteOthers(UUID defaultId) {
        entries.replaceAll((id, entry) -> !id.equals(defaultId) && entry.instance.isDefault()
            ? new Entry(entry.instance.withDefault(false), entry.built)
            : entry);
    }

    /** Removes an instance; its provider, if one was built, is closed after the grace period. */
    public boolean remove(UUID id) {
        synchronized (writeLock) {
            Entry removed = entries.remove(id);
            if (removed == null) {
                return false;
            }
            log.info("Removed provider instance {}", removed.instance.name());
            scheduleClose(removed);
            return true;
        }
    }

    public Optional<ProviderInstance> get(UUID id) {
        return Optional.ofNullable(entries.get(id)).map(entry -> entry.instance);
    }

    public Optional<ProviderInstance> defaultInstance() {
        return entries.values().stream()
            .map(entry -> entry.instance)
            .filter(ProviderInstance::isDefault)
            .findFirst();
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
        Entry entry = entries.get(id);
        if (entry == null) {
            throw new IllegalStateException("Provider instance '" + id + "' is not registered");
        }
        return entry.built.getOrBuild(() -> factory.build(entry.instance));
    }

    /** Closes every live and displaced provider at once and stops the closer. */
    @Override
    public void close() {
        synchronized (writeLock) {
            entries.values().forEach(this::closeQuietly);
            List.copyOf(pendingCloses).forEach(this::closeIfPending);
            closer.shutdownNow();
        }
    }

    private void scheduleClose(Entry entry) {
        pendingCloses.add(entry);
        try {
            closer.schedule(() -> closeIfPending(entry), closeGrace.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            closeIfPending(entry);
        }
    }

    private void closeIfPending(Entry entry) {
        if (pendingCloses.remove(entry)) {
            closeQuietly(entry);
        }
    }

    private void closeQuietly(Entry entry) {
        if (entry.built.current() instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                log.warn("Failed to close provider for instance {}", entry.instance.name(), e);
            }
        }
    }

    private static final class BuiltProvider {
        private GroveProvider provider;

        private synchronized GroveProvider getOrBuild(Supplier<GroveProvider> factory) {
            if (provider == null) {
                provider = factory.get();
            }
            return provider;
        }

        private synchronized GroveProvider current() {
            return provider;
        }
    }

    private static final class Entry {
        private final ProviderInstance instance;
        private final BuiltProvider built;

        private Entry(ProviderInstance instance, BuiltProvider built) {
            this.instance = instance;
            this.built = built;
        }
    }
}
