package org.orchard.api.service;

import org.orchard.api.dto.AcornHealth;
import org.orchard.core.model.EngineContainerPlot;
import org.orchard.core.model.Grove;
import org.orchard.core.model.GroveState;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which container groves have an acorn daemon connected, as the gateway reports it. Held in
 * memory: the gateway repeats every live connection, so a restarted trellis catches up within
 * one heartbeat, and a connection nobody repeats (a lost report, a dead gateway) stops counting.
 */
@Service
public class AcornHealthService {

    /** Three of the gateway's 30 s heartbeats. */
    static final Duration STALE_AFTER = Duration.ofSeconds(90);

    private record Report(boolean connected, Instant since, Instant reportedAt) {
        /** This report as it reads at {@code now}: a connection not repeated in time is gone. */
        AcornHealth at(Instant now) {
            if (connected && now.isAfter(reportedAt.plus(STALE_AFTER))) {
                return new AcornHealth(false, reportedAt);
            }
            return new AcornHealth(connected, since);
        }
    }

    private final AcornProperties properties;
    private final Clock clock;
    private final Map<UUID, Report> reports = new ConcurrentHashMap<>();

    @Autowired
    public AcornHealthService(AcornProperties properties) {
        this(properties, Clock.systemUTC());
    }

    AcornHealthService(AcornProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /** Records what the gateway says; "since" moves only when the answer changes. */
    public void report(UUID groveId, boolean connected) {
        Instant now = clock.instant();
        reports.compute(groveId, (id, previous) -> {
            Instant since = previous != null && previous.at(now).connected() == connected
                ? previous.at(now).since()
                : now;
            return new Report(connected, since, now);
        });
    }

    /**
     * The grove's acorn health, or null where acorn does not apply: acorn disabled, a VM or
     * pod grove, or a grove that is not {@code FLOURISHING}.
     */
    public AcornHealth health(Grove grove) {
        if (!properties.isEnabled() || grove.state() != GroveState.FLOURISHING
            || !(grove.plot() instanceof EngineContainerPlot)) {
            return null;
        }
        Report report = reports.get(grove.id());
        return report == null ? new AcornHealth(false, null) : report.at(clock.instant());
    }
}
