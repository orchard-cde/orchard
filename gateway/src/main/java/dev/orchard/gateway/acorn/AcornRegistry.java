package dev.orchard.gateway.acorn;

import dev.orchard.gateway.acorn.protocol.Messages;
import dev.orchard.gateway.api.TrellisApiClient;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The live acorn connections, one per grove. A newer connection replaces the
 * older one (the old daemon is closed). Every minute each connection is
 * rechecked against trellis and closed if its grove is being cleared; a
 * trellis outage leaves connections alone rather than dropping every grove.
 */
@Component
public final class AcornRegistry {

    private static final Logger log = LoggerFactory.getLogger(AcornRegistry.class);
    static final Duration DEFAULT_RECHECK_INTERVAL = Duration.ofSeconds(60);

    private final TrellisApiClient trellis;
    private final Clock clock;
    private final Duration recheckInterval;

    private final Map<UUID, AcornConnection> connections = new ConcurrentHashMap<>();
    private final Map<UUID, Instant> lastChecked = new ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;

    @Autowired
    public AcornRegistry(TrellisApiClient trellis) {
        this(trellis, Clock.systemUTC(), DEFAULT_RECHECK_INTERVAL);
    }

    public AcornRegistry(TrellisApiClient trellis, Clock clock, Duration recheckInterval) {
        this.trellis = trellis;
        this.clock = clock;
        this.recheckInterval = recheckInterval;
    }

    @PostConstruct
    void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "acorn-recheck");
            thread.setDaemon(true);
            return thread;
        });
        // Tick often; each connection is actually rechecked only once its interval passes.
        scheduler.scheduleAtFixedRate(this::recheckQuietly, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        for (AcornConnection connection : connections.values()) {
            connection.close();
        }
        connections.clear();
        lastChecked.clear();
    }

    /** Registers a handshaked connection, closing any older one for the grove. */
    public void register(AcornConnection connection) {
        AcornConnection previous = connections.put(connection.groveId(), connection);
        lastChecked.put(connection.groveId(), clock.instant());
        if (previous != null && previous != connection) {
            log.info("acorn grove {} reconnected; closing the previous connection", connection.groveId());
            previous.close();
        }
    }

    public void unregister(UUID groveId, AcornConnection connection) {
        if (connections.remove(groveId, connection)) {
            lastChecked.remove(groveId);
        }
    }

    public Optional<AcornConnection> connection(UUID groveId) {
        return Optional.ofNullable(connections.get(groveId));
    }

    /**
     * Opens a stream on the grove's connection. Fails with "acorn is not
     * connected" when the grove's daemon has no live connection — there is
     * deliberately no fallback transport.
     */
    public CompletableFuture<AcornStream> open(UUID groveId, Messages.Message open) {
        AcornConnection connection = connections.get(groveId);
        if (connection == null || connection.isClosed()) {
            return CompletableFuture.failedFuture(new IllegalStateException("acorn is not connected"));
        }
        return connection.openStream(open);
    }

    /** Rechecks every connection whose interval has elapsed, closing those trellis no longer allows. */
    void recheck() {
        Instant now = clock.instant();
        for (Map.Entry<UUID, AcornConnection> entry : connections.entrySet()) {
            UUID groveId = entry.getKey();
            Instant last = lastChecked.get(groveId);
            if (last != null && now.isBefore(last.plus(recheckInterval))) {
                continue;
            }
            TrellisApiClient.AgentStatus status;
            try {
                status = trellis.agentStatus(groveId);
            } catch (RuntimeException e) {
                log.warn("acorn recheck for grove {} could not ask trellis, keeping the connection: {}",
                        groveId, e.getMessage());
                continue;
            }
            lastChecked.put(groveId, clock.instant());
            if (status != TrellisApiClient.AgentStatus.ALLOWED) {
                log.info("acorn grove {} is {} in trellis; closing its connection", groveId, status);
                connections.remove(groveId, entry.getValue());
                lastChecked.remove(groveId);
                entry.getValue().close();
            }
        }
    }

    private void recheckQuietly() {
        try {
            recheck();
        } catch (RuntimeException e) {
            log.warn("acorn recheck failed: {}", e.getMessage());
        }
    }
}
