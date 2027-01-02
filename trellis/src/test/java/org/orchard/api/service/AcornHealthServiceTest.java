package org.orchard.api.service;

import org.orchard.api.dto.AcornHealth;
import org.orchard.core.model.ContainerRuntime;
import org.orchard.core.model.ContainerSpec;
import org.orchard.core.model.EngineContainerPlot;
import org.orchard.core.model.Grove;
import org.orchard.core.model.GroveState;
import org.orchard.core.model.PlotState;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AcornHealthServiceTest {

    private static final Instant START = Instant.parse("2026-12-30T00:00:00Z");

    private Instant now = START;
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };

    private static Grove containerGrove(GroveState state) {
        return Grove.plant(UUID.randomUUID(), "demo", "https://github.com/org/demo", "main")
            .withPlot(new EngineContainerPlot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "c-1",
                PlotState.ROOTED, START, START, null, ContainerRuntime.PODMAN, new ContainerSpec(2, 2048), null))
            .withState(state);
    }

    private AcornHealthService service(boolean enabled) {
        AcornProperties properties = new AcornProperties();
        properties.setEnabled(enabled);
        return new AcornHealthService(properties, clock);
    }

    private void after(long seconds) {
        now = now.plus(Duration.ofSeconds(seconds));
    }

    @Test
    void connectedThenDisconnectedThenReconnectedAreEachReflected() {
        AcornHealthService service = service(true);
        Grove grove = containerGrove(GroveState.FLOURISHING);
        assertThat(service.health(grove)).isEqualTo(new AcornHealth(false, null));

        service.report(grove.id(), true);
        assertThat(service.health(grove)).isEqualTo(new AcornHealth(true, START));

        after(30);
        service.report(grove.id(), true); // a heartbeat does not move "since"
        assertThat(service.health(grove)).isEqualTo(new AcornHealth(true, START));

        after(5);
        service.report(grove.id(), false);
        assertThat(service.health(grove)).isEqualTo(new AcornHealth(false, START.plusSeconds(35)));

        after(5);
        service.report(grove.id(), true);
        assertThat(service.health(grove)).isEqualTo(new AcornHealth(true, START.plusSeconds(40)));
        assertThat(grove.state()).isEqualTo(GroveState.FLOURISHING);
    }

    @Test
    void aConnectionNobodyReportsAnyMoreStopsCounting() {
        AcornHealthService service = service(true);
        Grove grove = containerGrove(GroveState.FLOURISHING);
        service.report(grove.id(), true);

        after(91);

        assertThat(service.health(grove)).isEqualTo(new AcornHealth(false, START));
        service.report(grove.id(), true);
        assertThat(service.health(grove)).isEqualTo(new AcornHealth(true, START.plusSeconds(91)));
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
