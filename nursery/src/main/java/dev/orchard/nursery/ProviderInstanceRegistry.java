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
import java.util.concurrent.atomic.AtomicReference;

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
    private final Set<Displaced> displaced = ConcurrentHashMap.newKeySet();
    private final AtomicReference<UUID> defaultId = new AtomicReference<>();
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
        Entry[] previous = new Entry[1];
        boolean[] stale = new boolean[1];
        entries.compute(instance.id(), (id, existing) -> {
            if (existing != null && instance.version() <= existing.instance.version()) {
                stale[0] = true;
                return existing;
            }
            if (existing != null && existing.instance.type() == instance.type()
                    && existing.instance.name().equals(instance.name())
                    && Objects.equals(existing.instance.config(), instance.config())) {
                return new Entry(instance, existing.provider);
            }
            previous[0] = existing;
            return new Entry(instance, null);
        });
        if (stale[0]) {
            log.debug("Ignored stale provider instance {} at version {}", instance.name(), instance.version());
            return;
        }
        log.info("Registered provider instance {} ({})", instance.name(), instance.type().id());
        if (instance.isDefault()) {
            UUID previousDefault = defaultId.getAndSet(instance.id());
            if (previousDefault != null && !previousDefault.equals(instance.id())) {
                demote(previousDefault);
            }
        } else {
            defaultId.compareAndSet(instance.id(), null);
        }
        if (previous[0] != null) {
            scheduleClose(previous[0]);
        }
    }

    /** Removes an instance; its provider, if one was built, is closed after the grace period. */
    public boolean remove(UUID id) {
        synchronized (writeLock) {
            Entry removed = entries.remove(id);
            if (removed == null) {
                return false;
            }
            log.info("Removed provider instance {}", removed.instance.name());
            defaultId.compareAndSet(id, null);
            scheduleClose(removed);
            return true;
        }
    }

    public Optional<ProviderInstance> get(UUID id) {
        return Optional.ofNullable(entries.get(id)).map(entry -> entry.instance);
    }

    public Optional<ProviderInstance> defaultInstance() {
        UUID id = defaultId.get();
        return id == null ? Optional.empty() : get(id);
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

    /** Closes every live and displaced provider at once and stops the closer. */
    @Override
    public void close() {
        synchronized (writeLock) {
            for (Entry entry : entries.values()) {
                closeQuietly(entry.provider, entry.instance.name());
            }
            for (Displaced pending : List.copyOf(displaced)) {
                closeIfPending(pending);
            }
            closer.shutdownNow();
        }
    }

    private void demote(UUID id) {
        entries.computeIfPresent(id, (key, current) -> current.instance.isDefault()
            ? new Entry(current.instance.withDefault(false), current.provider)
            : current);
    }

    private void scheduleClose(Entry entry) {
        if (entry.provider == null) {
            return;
        }
        Displaced pending = new Displaced(entry.provider, entry.instance.name());
        displaced.add(pending);
        try {
            closer.schedule(() -> closeIfPending(pending), closeGrace.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            closeIfPending(pending);
        }
    }

    private void closeIfPending(Displaced pending) {
        if (displaced.remove(pending)) {
            closeQuietly(pending.provider, pending.instanceName);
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

    private record Displaced(GroveProvider provider, String instanceName) {
    }

    private static final class Entry {
        private final ProviderInstance instance;
        private GroveProvider provider;

        private Entry(ProviderInstance instance, GroveProvider provider) {
            this.instance = instance;
            this.provider = provider;
        }
    }
}
