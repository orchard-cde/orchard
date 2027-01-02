package org.orchard.api.service;

import org.orchard.api.dto.AcornHealth;
import org.orchard.core.model.ContainerRuntime;
import org.orchard.core.model.ContainerSpec;
import org.orchard.core.model.EngineContainerPlot;
import org.orchard.core.model.Grove;
import org.orchard.core.model.GroveState;
import org.orchard.core.model.PlotState;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

class AcornHealthServiceTest {

    private static final Instant START = Instant.parse("2026-12-30T00:00:00Z");

    private static Grove containerGrove(GroveState state) {
        return Grove.plant(UUID.randomUUID(), "demo", "https://github.com/org/demo", "main")
            .withPlot(new EngineContainerPlot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "c-1",
                PlotState.ROOTED, START, START, null, ContainerRuntime.PODMAN, new ContainerSpec(2, 2048), null))
            .withState(state);
    }

    private static AcornHealthService service(boolean enabled) {
        AcornProperties properties = new AcornProperties();
        properties.setEnabled(enabled);
        return new AcornHealthService(properties);
    }

    @Test
    void connectedThenDisconnectedThenReconnectedAreEachReflected() {
        AcornHealthService service = service(true);
        Grove grove = containerGrove(GroveState.FLOURISHING);
        assertThat(service.health(grove)).isEqualTo(new AcornHealth(false, null));

        Instant before = Instant.now();
        service.report(grove.id(), true);
        AcornHealth connected = service.health(grove);
        assertThat(connected.connected()).isTrue();
        assertThat(connected.since()).isBetween(before, Instant.now());

        service.report(grove.id(), true); // a heartbeat does not move "since"
        assertThat(service.health(grove)).isEqualTo(connected);

        service.report(grove.id(), false);
        AcornHealth disconnected = service.health(grove);
        assertThat(disconnected.connected()).isFalse();
        assertThat(disconnected.since()).isAfter(connected.since());

        service.report(grove.id(), true);
        AcornHealth reconnected = service.health(grove);
        assertThat(reconnected.connected()).isTrue();
        assertThat(reconnected.since()).isAfter(disconnected.since());
        assertThat(grove.state()).isEqualTo(GroveState.FLOURISHING);
    }

    @Test
    void aConnectionNobodyReportsAnyMoreStopsCounting() {
        AcornHealthService service = service(true);
        Grove grove = containerGrove(GroveState.FLOURISHING);
        service.report(grove.id(), true);
        Instant reported = service.health(grove).since();
        Instant later = reported.plusSeconds(91);

        try (MockedStatic<Instant> time = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            time.when(Instant::now).thenReturn(later);

            assertThat(service.health(grove)).isEqualTo(new AcornHealth(false, reported));
            service.report(grove.id(), true);
            assertThat(service.health(grove)).isEqualTo(new AcornHealth(true, later));
        }
    }

    @Test
    void groveWithoutAcornHasNoHealth() {
        Grove grove = containerGrove(GroveState.FLOURISHING);
        AcornHealthService disabled = service(false);
        disabled.report(grove.id(), false);

        assertThat(disabled.health(grove)).isNull();
        assertThat(service(true).health(containerGrove(GroveState.DORMANT))).isNull();
        assertThat(service(true).health(
            Grove.plant(UUID.randomUUID(), "vm", "https://github.com/org/demo", "main")
                .withState(GroveState.FLOURISHING))).isNull();
    }
}
