package dev.orchard.trellis;

import dev.orchard.api.event.GroveStateChangedEvent;
import dev.orchard.api.event.ProviderInstanceChangedEvent;
import dev.orchard.core.model.Grove;
import dev.orchard.core.model.GroveState;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.VmPlot;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.roots.entity.GroveEntity;
import dev.orchard.roots.repository.GroveRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GroveReconcilerTest {

    @Mock private GroveRepository groveRepository;
    @Mock private ProviderInstanceRegistry registry;
    @Mock private GroveProvider provider;
    @Mock private ApplicationEventPublisher publisher;
    private final TransactionTemplate transactions =
        new TransactionTemplate(org.mockito.Mockito.mock(PlatformTransactionManager.class));

    @BeforeEach
    void transitionsApply() {
        lenient().when(groveRepository.transitionIfState(any(), any(), any(), any())).thenReturn(1);
        lenient().when(groveRepository.transitionIfState(any(), any(), any())).thenReturn(1);
    }

    private void verifyTransition(GroveEntity entity, GroveState expected, GroveState next) {
        verify(groveRepository).transitionIfState(entity.getId(), expected, next);
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
    }

    private void verifyPlotTransition(GroveEntity entity, GroveState expected, GroveState next) {
        verify(groveRepository).transitionIfState(eq(entity.getId()), eq(expected), eq(next), any());
        verify(groveRepository, never()).transitionIfState(any(), any(), any());
    }

    private void stillInPlace(GroveEntity entity) {
        lenient().when(groveRepository.findById(entity.getId())).thenReturn(java.util.Optional.of(entity));
    }

    private static final UUID OWNER = UUID.fromString("5c8e7f60-9102-43b4-8de0-4b5c6d7e8f90");
    private static final UUID GONE = UUID.fromString("6d9f8071-a213-44c5-9ef1-5c6d7e8f9001");

    /**
     * A grove in CLEARING means teardown started and did not finish. The reconciler attempts no
     * teardown, so it must not report success — ORPHANED preserves the row for operator action.
     * A future change may upgrade this to a provider-owned re-attempt (#228).
     */
    @Test
    void interruptedTeardownIsMarkedOrphanedNotCleared() {
        Grove grove = Grove
            .plant(UUID.randomUUID(), "interrupted", "https://example.invalid/r.git", "main")
            .withState(GroveState.CLEARING);
        GroveEntity entity = GroveEntity.fromModel(grove);

        when(groveRepository.findActiveGroves()).thenReturn(List.of());
        when(groveRepository.findByState(GroveState.PREPARING)).thenReturn(List.of());
        when(groveRepository.findByState(GroveState.CLEARING)).thenReturn(List.of(entity));

        new GroveReconciler(groveRepository, registry, publisher, transactions).run(null);

        assertThat(entity.getState()).isEqualTo(GroveState.ORPHANED);
        assertThat(entity.getState()).isNotEqualTo(GroveState.CLEARED);
    }

    private VmPlot closedPortPlot(UUID providerId) {
        return new VmPlot(UUID.randomUUID(), UUID.randomUUID(), providerId, "i-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), "127.0.0.1", 1, List.of(), null);
    }

    private GroveEntity flourishing(VmPlot plot) {
        Grove grove = Grove
            .plant(UUID.randomUUID(), "g", "https://example.invalid/r.git", "main")
            .withState(GroveState.FLOURISHING)
            .withPlot(plot);
        return GroveEntity.fromModel(grove);
    }

    private void reconcile(GroveEntity entity) {
        when(groveRepository.findActiveGroves()).thenReturn(List.of(entity));
        when(groveRepository.findByState(GroveState.PREPARING)).thenReturn(List.of());
        when(groveRepository.findByState(GroveState.CLEARING)).thenReturn(List.of());
        new GroveReconciler(groveRepository, registry, publisher, transactions).run(null);
    }

    @Test
    void flourishing_inspectRooted_staysFlourishing() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity entity = flourishing(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any())).thenReturn(CompletableFuture.completedFuture(plot));

        reconcile(entity);

        assertThat(entity.getState()).isEqualTo(GroveState.FLOURISHING);
    }

    @Test
    void flourishing_inspectWithered_blighted() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity entity = flourishing(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any()))
            .thenReturn(CompletableFuture.completedFuture(plot.withState(PlotState.WITHERED)));

        reconcile(entity);

        assertThat(entity.getState()).isEqualTo(GroveState.BLIGHTED);
    }

    @Test
    void flourishing_unregisteredProvider_blighted() {
        GroveEntity entity = flourishing(closedPortPlot(GONE));
        when(registry.provider(GONE)).thenThrow(new IllegalStateException("no provider gone"));

        reconcile(entity);

        assertThat(entity.getState()).isEqualTo(GroveState.BLIGHTED);
    }

    @Test
    void grove_withUnknownProviderInstance_isMarkedBlightedAndRunContinues() {
        GroveEntity orphan = flourishing(closedPortPlot(GONE));
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity healthy = flourishing(plot);
        when(registry.provider(GONE))
            .thenThrow(new IllegalStateException("Provider instance '" + GONE + "' is not registered"));
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any())).thenReturn(CompletableFuture.completedFuture(plot));
        when(groveRepository.findActiveGroves()).thenReturn(List.of(orphan, healthy));
        when(groveRepository.findByState(GroveState.PREPARING)).thenReturn(List.of());
        when(groveRepository.findByState(GroveState.CLEARING)).thenReturn(List.of());

        new GroveReconciler(groveRepository, registry, publisher, transactions).run(null);

        assertThat(orphan.getState()).isEqualTo(GroveState.BLIGHTED);
        verifyTransition(orphan, GroveState.FLOURISHING, GroveState.BLIGHTED);
        assertThat(healthy.getState()).isEqualTo(GroveState.FLOURISHING);
        verify(provider).inspect(any());
    }

    @Test
    void flourishing_inspectNeverCompletes_blightedAfterTimeout() {
        GroveEntity entity = flourishing(closedPortPlot(OWNER));
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any())).thenReturn(new CompletableFuture<>());
        when(groveRepository.findActiveGroves()).thenReturn(List.of(entity));
        when(groveRepository.findByState(GroveState.PREPARING)).thenReturn(List.of());
        when(groveRepository.findByState(GroveState.CLEARING)).thenReturn(List.of());

        new GroveReconciler(groveRepository, registry, publisher, transactions, Duration.ofMillis(20)).run(null);

        assertThat(entity.getState()).isEqualTo(GroveState.BLIGHTED);
    }

    @Test
    void flourishing_inspectThrows_blighted() {
        GroveEntity entity = flourishing(closedPortPlot(OWNER));
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any()))
            .thenReturn(CompletableFuture.failedFuture(new RuntimeException("boom")));

        reconcile(entity);

        assertThat(entity.getState()).isEqualTo(GroveState.BLIGHTED);
    }

    private GroveEntity dormantGrove(VmPlot plot) {
        Grove grove = Grove
            .plant(UUID.randomUUID(), "g", "https://example.invalid/r.git", "main")
            .withState(GroveState.DORMANT)
            .withPlot(plot);
        GroveEntity entity = GroveEntity.fromModel(grove);
        stillInPlace(entity);
        return entity;
    }

    private void reconcileDormant(GroveEntity entity) {
        when(groveRepository.findActiveGroves()).thenReturn(List.of());
        when(groveRepository.findByState(GroveState.PREPARING)).thenReturn(List.of());
        when(groveRepository.findByState(GroveState.CLEARING)).thenReturn(List.of());
        when(groveRepository.findByState(GroveState.DORMANT)).thenReturn(List.of(entity));
        new GroveReconciler(groveRepository, registry, publisher, transactions).run(null);
    }

    @Test
    void dormantGroveWithRootedPlot_reRunsDormant_persistsDormantPlot() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity entity = dormantGrove(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any())).thenReturn(CompletableFuture.completedFuture(plot));
        when(provider.dormant(any()))
            .thenReturn(CompletableFuture.completedFuture(plot.withState(PlotState.DORMANT)));

        reconcileDormant(entity);

        verify(provider).dormant(plot);
        assertThat(entity.getState()).isEqualTo(GroveState.DORMANT);
        assertThat(entity.plot().state()).isEqualTo(PlotState.DORMANT);
        verifyPlotTransition(entity, GroveState.DORMANT, GroveState.DORMANT);
    }

    @Test
    void dormantGroveWithWiltingPlot_reRunsDormant() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity entity = dormantGrove(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any()))
            .thenReturn(CompletableFuture.completedFuture(plot.withState(PlotState.WILTING)));
        when(provider.dormant(any()))
            .thenReturn(CompletableFuture.completedFuture(plot.withState(PlotState.DORMANT)));

        reconcileDormant(entity);

        verify(provider).dormant(any());
        assertThat(entity.plot().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void dormantGroveWithDormantPlot_persistsDormant_noProviderMutation() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity entity = dormantGrove(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any()))
            .thenReturn(CompletableFuture.completedFuture(plot.withState(PlotState.DORMANT)));

        reconcileDormant(entity);

        verify(provider, never()).dormant(any());
        assertThat(entity.getState()).isEqualTo(GroveState.DORMANT);
        assertThat(entity.plot().state()).isEqualTo(PlotState.DORMANT);
        verifyPlotTransition(entity, GroveState.DORMANT, GroveState.DORMANT);
    }

    @Test
    void dormantGroveWithDormantPlot_thatMayHoldCompute_isReleased() {
        VmPlot plot = closedPortPlot(OWNER);
        VmPlot off = (VmPlot) plot.withState(PlotState.DORMANT);
        GroveEntity entity = dormantGrove(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any())).thenReturn(CompletableFuture.completedFuture(off));
        when(provider.dormantMayHoldCompute()).thenReturn(true);
        when(provider.dormant(any())).thenReturn(CompletableFuture.completedFuture(off));

        reconcileDormant(entity);

        verify(provider).dormant(off);
        assertThat(entity.getState()).isEqualTo(GroveState.DORMANT);
        assertThat(entity.plot().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void dormantGrove_dormantFails_blighted() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity entity = dormantGrove(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any())).thenReturn(CompletableFuture.completedFuture(plot));
        when(provider.dormant(any()))
            .thenReturn(CompletableFuture.failedFuture(new RuntimeException("boom")));

        reconcileDormant(entity);

        assertThat(entity.getState()).isEqualTo(GroveState.BLIGHTED);
        verifyTransition(entity, GroveState.DORMANT, GroveState.BLIGHTED);
    }

    @Test
    void flourishingWithDormantPlot_becomesBlightedWithDormantPlot() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity entity = flourishing(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any()))
            .thenReturn(CompletableFuture.completedFuture(plot.withState(PlotState.DORMANT)));

        reconcile(entity);

        ArgumentCaptor<String> plotJson = ArgumentCaptor.forClass(String.class);
        verify(groveRepository).transitionIfState(eq(entity.getId()), eq(GroveState.FLOURISHING),
            eq(GroveState.BLIGHTED), plotJson.capture());
        assertThat(plotJson.getValue()).isEqualTo(GroveEntity.serializePlot(plot.withState(PlotState.DORMANT)));
        assertThat(entity.getState()).isEqualTo(GroveState.BLIGHTED);
        assertThat(entity.plot().state()).isEqualTo(PlotState.DORMANT);
    }

    private static final UUID OTHER = UUID.fromString("7ea09182-b324-45d6-8f02-6d7e8f900112");

    private GroveEntity dormantOn(VmPlot plot) {
        Grove grove = Grove
            .plant(UUID.randomUUID(), "d", "https://example.invalid/r.git", "main")
            .withState(GroveState.DORMANT)
            .withPlot(plot);
        GroveEntity entity = GroveEntity.fromModel(grove);
        stillInPlace(entity);
        return entity;
    }

    private GroveReconciler reconciler(ExecutorService executor) {
        return new GroveReconciler(groveRepository, registry, publisher, transactions, Duration.ofSeconds(1), executor);
    }

    @Test
    void reconcileInstance_inspectsOnlyThatInstancesFlourishingAndDormantGroves() {
        VmPlot mine = closedPortPlot(OWNER);
        VmPlot theirs = closedPortPlot(OTHER);
        GroveEntity flourishingMine = flourishing(mine);
        GroveEntity flourishingTheirs = flourishing(theirs);
        VmPlot dormantPlot = closedPortPlot(OWNER).withState(PlotState.DORMANT);
        GroveEntity dormantMine = dormantOn(dormantPlot);
        GroveEntity dormantTheirs = dormantOn(closedPortPlot(OTHER).withState(PlotState.DORMANT));
        when(groveRepository.findByState(GroveState.FLOURISHING))
            .thenReturn(List.of(flourishingMine, flourishingTheirs));
        when(groveRepository.findByState(GroveState.DORMANT)).thenReturn(List.of(dormantMine, dormantTheirs));
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any())).thenReturn(CompletableFuture.completedFuture(mine));
        when(provider.inspect(dormantPlot)).thenReturn(CompletableFuture.completedFuture(dormantPlot));

        reconciler(Executors.newVirtualThreadPerTaskExecutor()).reconcileInstance(OWNER);

        verify(registry, never()).provider(OTHER);
        verify(provider).inspect(mine);
        verify(provider).inspect(dormantPlot);
        assertThat(flourishingMine.getState()).isEqualTo(GroveState.FLOURISHING);
        assertThat(dormantMine.getState()).isEqualTo(GroveState.DORMANT);
        verifyPlotTransition(dormantMine, GroveState.DORMANT, GroveState.DORMANT);
    }

    @Test
    void reconcileInstance_leavesInFlightStatesAlone() {
        GroveEntity planting = GroveEntity.fromModel(Grove
            .plant(UUID.randomUUID(), "p", "https://example.invalid/r.git", "main")
            .withState(GroveState.PLANTING)
            .withPlot(closedPortPlot(OWNER)));
        when(groveRepository.findByState(GroveState.FLOURISHING)).thenReturn(List.of());
        when(groveRepository.findByState(GroveState.DORMANT)).thenReturn(List.of());

        reconciler(Executors.newVirtualThreadPerTaskExecutor()).reconcileInstance(OWNER);

        assertThat(planting.getState()).isEqualTo(GroveState.PLANTING);
        verify(groveRepository, never()).findByState(GroveState.PLANTING);
        verify(groveRepository, never()).findByState(GroveState.PREPARING);
        verify(groveRepository, never()).findByState(GroveState.CLEARING);
        verify(groveRepository, never()).findActiveGroves();
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
        verify(groveRepository, never()).transitionIfState(any(), any(), any());
        verifyNoInteractions(registry, provider);
    }

    @Test
    void reconcileInstance_marksAnUnreachableFlourishingGroveBlighted() {
        GroveEntity entity = flourishing(closedPortPlot(OWNER));
        when(groveRepository.findByState(GroveState.FLOURISHING)).thenReturn(List.of(entity));
        when(groveRepository.findByState(GroveState.DORMANT)).thenReturn(List.of());
        when(registry.provider(OWNER)).thenThrow(new IllegalStateException("not registered"));

        reconciler(Executors.newVirtualThreadPerTaskExecutor()).reconcileInstance(OWNER);

        assertThat(entity.getState()).isEqualTo(GroveState.BLIGHTED);
        verifyTransition(entity, GroveState.FLOURISHING, GroveState.BLIGHTED);
    }

    @Test
    void reconcileInstance_runsUnderTheSameLockAsStartupReconciliation() throws Exception {
        CountDownLatch runInside = new CountDownLatch(1);
        CountDownLatch releaseRun = new CountDownLatch(1);
        CountDownLatch instanceLoaded = new CountDownLatch(1);
        when(groveRepository.findActiveGroves()).thenAnswer(inv -> {
            runInside.countDown();
            assertThat(releaseRun.await(10, TimeUnit.SECONDS)).isTrue();
            return List.of();
        });
        when(groveRepository.findByState(any())).thenAnswer(inv -> {
            if (inv.getArgument(0) == GroveState.FLOURISHING) {
                instanceLoaded.countDown();
            }
            return List.of();
        });
        GroveReconciler reconciler = reconciler(Executors.newVirtualThreadPerTaskExecutor());
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<?> startup = threads.submit(() -> reconciler.run(null));
            assertThat(runInside.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> instance = threads.submit(() -> reconciler.reconcileInstance(OWNER));

            assertThat(instanceLoaded.await(300, TimeUnit.MILLISECONDS)).isFalse();
            releaseRun.countDown();
            startup.get(10, TimeUnit.SECONDS);
            instance.get(10, TimeUnit.SECONDS);
            assertThat(instanceLoaded.getCount()).isZero();
        } finally {
            releaseRun.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    void onProviderInstanceChanged_submitsReconcileInstanceToTheExecutor() {
        List<Runnable> submitted = new ArrayList<>();
        ExecutorService recording = new AbstractExecutorService() {
            public void execute(Runnable command) { submitted.add(command); }
            public void shutdown() { }
            public List<Runnable> shutdownNow() { return List.of(); }
            public boolean isShutdown() { return false; }
            public boolean isTerminated() { return false; }
            public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        };
        GroveEntity entity = flourishing(closedPortPlot(OWNER));
        when(groveRepository.findByState(GroveState.FLOURISHING)).thenReturn(List.of(entity));
        when(groveRepository.findByState(GroveState.DORMANT)).thenReturn(List.of());
        when(registry.provider(OWNER)).thenThrow(new IllegalStateException("not registered"));

        reconciler(recording).onProviderInstanceChanged(new ProviderInstanceChangedEvent(OWNER));

        assertThat(submitted).hasSize(1);
        verifyNoInteractions(groveRepository);
        submitted.get(0).run();
        assertThat(entity.getState()).isEqualTo(GroveState.BLIGHTED);
    }

    @Test
    void flourishingSnapshotWhoseRowMoved_isLeftAlone() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity entity = flourishing(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any()))
            .thenReturn(CompletableFuture.completedFuture(plot.withState(PlotState.WITHERED)));
        when(groveRepository.transitionIfState(any(), eq(GroveState.FLOURISHING), any())).thenReturn(0);

        reconcile(entity);

        verifyTransition(entity, GroveState.FLOURISHING, GroveState.BLIGHTED);
        verify(groveRepository, never()).save(any());
        verifyNoInteractions(publisher);
    }

    @Test
    void dormantSnapshotWhoseRowMovedToPlanting_getsNoDormantCall() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity snapshot = dormantGrove(plot);
        GroveEntity current = GroveEntity.fromModel(Grove
            .plant(UUID.randomUUID(), "g", "https://example.invalid/r.git", "main")
            .withState(GroveState.PLANTING).withPlot(plot));
        when(groveRepository.findById(snapshot.getId())).thenReturn(java.util.Optional.of(current));
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any())).thenReturn(CompletableFuture.completedFuture(plot));

        reconcileDormant(snapshot);

        verify(provider, never()).dormant(any());
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
        verify(groveRepository, never()).transitionIfState(any(), any(), any());
        verifyNoInteractions(publisher);
    }

    @Test
    void reconcilerWrite_publishesTheStateChange() {
        VmPlot plot = closedPortPlot(OWNER);
        GroveEntity entity = flourishing(plot);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.inspect(any()))
            .thenReturn(CompletableFuture.completedFuture(plot.withState(PlotState.WITHERED)));

        reconcile(entity);

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(publisher).publishEvent(event.capture());
        GroveStateChangedEvent published = (GroveStateChangedEvent) event.getValue();
        assertThat(published.groveId()).isEqualTo(entity.getId());
        assertThat(published.previousState()).isEqualTo(GroveState.FLOURISHING);
        assertThat(published.newState()).isEqualTo(GroveState.BLIGHTED);
    }

    @Test
    void close_shutsTheExecutorDown() {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

        reconciler(executor).close();

        assertThat(executor.isShutdown()).isTrue();
    }
}
