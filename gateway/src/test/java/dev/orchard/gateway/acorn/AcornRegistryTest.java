package dev.orchard.gateway.acorn;

import dev.orchard.gateway.acorn.protocol.Messages;
import dev.orchard.gateway.api.TrellisApiClient;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AcornRegistryTest {

    /** A clock the test can advance by hand. */
    static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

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
    }

    private final UUID groveId = UUID.randomUUID();
    private final TrellisApiClient trellis = mock(TrellisApiClient.class);
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-28T00:00:00Z"));

    private AcornRegistry registry() {
        return new AcornRegistry(trellis, clock, Duration.ofSeconds(60));
    }

    private AcornConnection connection(AtomicBoolean transportClosed) {
        return new AcornConnection(groveId, new AcornConnection.Transport() {
            @Override
            public void send(byte[] frameBytes) {
            }

            @Override
            public void close() {
                transportClosed.set(true);
            }
        }, () -> {}, () -> {});
    }

    @Test
    void openWithoutAConnectionFailsWithNotConnected() {
        AcornRegistry registry = registry();

        assertThatThrownBy(() -> registry.open(groveId, new Messages.OpenExec("cat", Map.of(), ""))
                .get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("acorn is not connected");
    }

    @Test
    void newerConnectionReplacesOlder() {
        AcornRegistry registry = registry();
        AtomicBoolean firstClosed = new AtomicBoolean();
        AtomicBoolean secondClosed = new AtomicBoolean();
        AcornConnection first = connection(firstClosed);
        AcornConnection second = connection(secondClosed);

        registry.register(first);
        registry.register(second);
        first.flush();

        assertThat(firstClosed).isTrue();
        assertThat(secondClosed).isFalse();
        assertThat(registry.connection(groveId)).contains(second);

        // The replaced connection's late unregister must not evict the new one.
        registry.unregister(groveId, first);
        assertThat(registry.connection(groveId)).contains(second);
    }

    @Test
    void recheckClosesAClearedGroveOnceTheIntervalPasses() {
        AcornRegistry registry = registry();
        AtomicBoolean transportClosed = new AtomicBoolean();
        AcornConnection connection = connection(transportClosed);
        registry.register(connection);
        when(trellis.agentStatus(groveId)).thenReturn(TrellisApiClient.AgentStatus.CLEARED);

        // Not yet due: the 60s interval has not elapsed.
        registry.recheck();
        assertThat(transportClosed).isFalse();
        assertThat(registry.connection(groveId)).isPresent();

        clock.advance(Duration.ofSeconds(61));
        registry.recheck();
        connection.flush();

        assertThat(transportClosed).isTrue();
        assertThat(registry.connection(groveId)).isEmpty();
    }

    @Test
    void recheckKeepsTheConnectionWhenTrellisCannotAnswer() {
        AcornRegistry registry = registry();
        AtomicBoolean transportClosed = new AtomicBoolean();
        registry.register(connection(transportClosed));
        when(trellis.agentStatus(groveId)).thenThrow(new IllegalStateException("trellis down"));

        clock.advance(Duration.ofSeconds(61));
        registry.recheck();

        assertThat(transportClosed).isFalse();
        assertThat(registry.connection(groveId)).isPresent();
    }

    @Test
    void recheckKeepsAnAllowedGrove() {
        AcornRegistry registry = registry();
        AtomicBoolean transportClosed = new AtomicBoolean();
        registry.register(connection(transportClosed));
        when(trellis.agentStatus(groveId)).thenReturn(TrellisApiClient.AgentStatus.ALLOWED);

        clock.advance(Duration.ofSeconds(61));
        registry.recheck();

        assertThat(transportClosed).isFalse();
        assertThat(registry.connection(groveId)).isPresent();
    }

    @Test
    void connectionChangesAreReportedToTrellis_andSshFailsWhileDisconnected() {
        AcornRegistry registry = registry();
        AcornConnection first = connection(new AtomicBoolean());

        registry.register(first);
        verify(trellis, timeout(5000)).reportAcorn(groveId, true);

        first.close();
        registry.unregister(groveId, first);
        verify(trellis, timeout(5000)).reportAcorn(groveId, false);
        assertThatThrownBy(() -> registry.open(groveId, new Messages.OpenExec("cat", Map.of(), ""))
                .get(5, TimeUnit.SECONDS))
                .hasRootCauseMessage("acorn is not connected");

        registry.register(connection(new AtomicBoolean()));
        verify(trellis, timeout(5000).times(2)).reportAcorn(groveId, true);
    }

    @Test
    void aLiveConnectionIsReportedAgainEveryHeartbeat() {
        AcornRegistry registry = registry();
        registry.register(connection(new AtomicBoolean()));
        verify(trellis, timeout(5000)).reportAcorn(groveId, true);
        when(trellis.agentStatus(groveId)).thenReturn(TrellisApiClient.AgentStatus.ALLOWED);

        registry.recheck();
        verify(trellis, after(200).times(1)).reportAcorn(groveId, true);
        clock.advance(Duration.ofSeconds(31));
        registry.recheck();

        verify(trellis, timeout(5000).times(2)).reportAcorn(groveId, true);
    }

    @Test
    void aTrellisThatDoesNotAnswerNeverHoldsUpTheRegistry() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            release.await();
            return null;
        }).when(trellis).reportAcorn(groveId, true);
        AcornRegistry registry = registry();
        AcornConnection connection = connection(new AtomicBoolean());

        Thread caller = Thread.ofVirtual().start(() -> {
            registry.register(connection);
            registry.unregister(groveId, connection);
        });

        assertThat(caller.join(Duration.ofSeconds(5))).isTrue();
        release.countDown();
        verify(trellis, timeout(5000)).reportAcorn(groveId, false);
    }
}
