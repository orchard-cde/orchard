package org.orchard.api.service;

import org.orchard.api.dto.CreateBeeRequest;
import org.orchard.api.event.BeeAttachedEvent;
import org.orchard.api.event.BeeRemovedEvent;
import org.orchard.api.event.BeeStateChangedEvent;
import org.orchard.apiary.BeeKeeper;
import org.orchard.apiary.BeeKeeperRegistry;
import org.orchard.core.model.*;
import org.orchard.nursery.GroveProvider;
import org.orchard.nursery.ProviderInstanceRegistry;
import org.orchard.vine.CommandRunner;
import org.orchard.vine.Vine;
import org.orchard.roots.entity.BeeEntity;
import org.orchard.roots.entity.GroveEntity;
import org.orchard.roots.repository.BeeRepository;
import org.orchard.roots.entity.FruitEntity;
import org.orchard.roots.repository.FruitRepository;
import org.orchard.roots.repository.GroveRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BeeServiceTest {

    @Mock private BeeKeeperRegistry beeKeeperRegistry;
    @Mock private BeeRepository beeRepository;
    @Mock private GroveRepository groveRepository;
    @Mock private CredentialResolver credentialResolver;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private ProviderInstanceRegistry registry;
    @Mock private FruitRepository fruitRepository;

    private BeeService beeService;

    private final UUID groveId = UUID.randomUUID();
    private final UUID cultivatorId = UUID.randomUUID();

    private static final String VM_WORKSPACE = "/vm/provider-workspace";
    private static final UUID P = UUID.fromString("a1d3c4b5-e657-4809-b235-901122334455");
    private static final UUID OWNER = UUID.fromString("b2e4d5c6-f768-491a-8346-a12233445566");

    @BeforeEach
    void setUp() {
        beeService = new BeeService(beeKeeperRegistry, beeRepository, groveRepository,
            credentialResolver, eventPublisher, registry, fruitRepository);
        lenient().when(registry.get(any())).thenReturn(Optional.of(mock(ProviderInstance.class)));
    }

    /**
     * Stubs the registry -> provider -> vine -> commands chain that {@code commandRunnerFor} walks.
     * Lenient: attach and wake resolve it on the after-commit thread, which a test that never
     * commits does not reach.
     */
    private CommandRunner stubCommandRunner() {
        GroveProvider provider = mock(GroveProvider.class);
        Vine vine = mock(Vine.class);
        CommandRunner runner = mock(CommandRunner.class);
        lenient().when(registry.provider(any())).thenReturn(provider);
        lenient().when(provider.vine(any())).thenReturn(vine);
        lenient().when(provider.workspacePath(any())).thenReturn(VM_WORKSPACE);
        lenient().when(vine.commands()).thenReturn(runner);
        return runner;
    }

    @Test
    void attachBee_groveNotFlourishing_throwsIllegalState() {
        GroveEntity groveEntity = mock(GroveEntity.class);
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(groveEntity.getState()).thenReturn(GroveState.PLANTING);

        CreateBeeRequest request = new CreateBeeRequest(BeeType.CLAUDE_CODE, null, null);

        assertThatThrownBy(() -> beeService.attachBee(groveId, cultivatorId, request))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("FLOURISHING");
    }

    @Test
    void attachBee_unregisteredBeeType_throwsIllegalArgument() {
        GroveEntity groveEntity = mock(GroveEntity.class);
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
        when(beeKeeperRegistry.get(BeeType.CLAUDE_CODE)).thenReturn(Optional.empty());

        CreateBeeRequest request = new CreateBeeRequest(BeeType.CLAUDE_CODE, null, null);

        assertThatThrownBy(() -> beeService.attachBee(groveId, cultivatorId, request))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("CLAUDE_CODE");
    }

    @Test
    void attachBee_persistsBeeInHatchingState() {
        setupFlourishingGrove();
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        stubCommandRunner();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            CreateBeeRequest request = new CreateBeeRequest(BeeType.CLAUDE_CODE, "1.0", null);
            Bee result = beeService.attachBee(groveId, cultivatorId, request);

            assertThat(result.state()).isEqualTo(BeeState.HATCHING);
            assertThat(result.groveId()).isEqualTo(groveId);
            assertThat(result.type()).isEqualTo(BeeType.CLAUDE_CODE);

            ArgumentCaptor<BeeEntity> captor = ArgumentCaptor.forClass(BeeEntity.class);
            verify(beeRepository).save(captor.capture());
            assertThat(captor.getValue().getState()).isEqualTo(BeeState.HATCHING);
        }
    }

    @Test
    void commandRunner_usesPersistedSshPort() {
        GroveEntity groveEntity = mock(GroveEntity.class);
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
        VmPlot persisted = new VmPlot(UUID.randomUUID(), groveId, OWNER, "vm-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), "10.0.0.5", 2222, List.of(), VmSpec.small());
        when(groveEntity.plot()).thenReturn(persisted);
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        lenient().when(keeper.install(any(), any(), any(), any())).thenReturn(new CompletableFuture<>());
        GroveProvider provider = mock(GroveProvider.class);
        Vine vine = mock(Vine.class);
        when(registry.provider(OWNER)).thenReturn(provider);
        when(provider.vine(any())).thenReturn(vine);
        when(vine.commands()).thenReturn(mock(CommandRunner.class));

        attachRunningCallbacks();

        ArgumentCaptor<Plot> plotCaptor = ArgumentCaptor.forClass(Plot.class);
        verify(provider, timeout(500)).vine(plotCaptor.capture());
        assertThat(plotCaptor.getValue()).isEqualTo(persisted);
        assertThat(((VmPlot) plotCaptor.getValue()).sshPort()).isEqualTo(2222);
    }

    @Test
    void attachBee_registersAfterCommitCallback() {
        setupFlourishingGrove();
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        stubCommandRunner();
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE));
        when(keeper.install(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(bee));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    TransactionSynchronization sync = invocation.getArgument(0);
                    sync.afterCommit();
                    return null;
                });

            CreateBeeRequest request = new CreateBeeRequest(BeeType.CLAUDE_CODE, null, null);
            beeService.attachBee(groveId, cultivatorId, request);

            verify(keeper, timeout(500)).install(any(Bee.class), any(BeeSpec.class), any(CommandRunner.class), eq(VM_WORKSPACE));
        }
    }

    @Test
    void attachBee_publishesBeeAttachedEventAfterCommit() {
        setupFlourishingGrove();
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        stubCommandRunner();
        // Provisioning runs on another thread after commit and may not reach install() before
        // this test ends; the stub only keeps that thread quiet, so it must not be strict.
        lenient().when(keeper.install(any(), any(), any(), any()))
            .thenReturn(CompletableFuture.completedFuture(Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE))));
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);

            Bee bee = beeService.attachBee(groveId, cultivatorId,
                new CreateBeeRequest(BeeType.CLAUDE_CODE, "1.0", Map.of("apiKey", "secret")));

            verify(eventPublisher, never()).publishEvent(any());

            registered.forEach(TransactionSynchronization::afterCommit);

            ArgumentCaptor<BeeAttachedEvent> published = ArgumentCaptor.forClass(BeeAttachedEvent.class);
            verify(eventPublisher).publishEvent(published.capture());
            BeeAttachedEvent event = published.getValue();
            assertThat(event.beeId()).isEqualTo(bee.id());
            assertThat(event.groveId()).isEqualTo(groveId);
            assertThat(event.beeType()).isEqualTo(BeeType.CLAUDE_CODE);
            assertThat(event.version()).isEqualTo("1.0");
            assertThat(event.state()).isEqualTo(BeeState.HATCHING);
            assertThat(event.attachedAt()).isEqualTo(bee.hatchedAt());
        }
    }

    @Test
    void getBee_returnsBee() {
        BeeEntity entity = mock(BeeEntity.class);
        UUID beeId = UUID.randomUUID();
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE));
        when(entity.toModel()).thenReturn(bee);

        Optional<Bee> result = beeService.getBee(groveId, beeId);

        assertThat(result).isPresent().contains(bee);
    }

    @Test
    void getBee_notFound_returnsEmpty() {
        when(beeRepository.findById(any())).thenReturn(Optional.empty());

        assertThat(beeService.getBee(groveId, UUID.randomUUID())).isEmpty();
    }

    private BeeEntity beeEntityInAnotherGrove(UUID beeId, BeeState state, BeeKeeper keeper) {
        BeeEntity entity = mock(BeeEntity.class);
        UUID otherGroveId = UUID.randomUUID();
        Bee bee = Bee.hatching(otherGroveId, BeeSpec.of(BeeType.CLAUDE_CODE)).withState(state);
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(otherGroveId);
        lenient().when(entity.toModel()).thenReturn(bee);
        lenient().when(beeKeeperRegistry.get(BeeType.CLAUDE_CODE)).thenReturn(Optional.of(keeper));
        GroveEntity groveEntity = mock(GroveEntity.class);
        lenient().when(groveEntity.plot()).thenReturn(plotOwnedBy(P));
        lenient().when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
        lenient().when(groveRepository.findById(otherGroveId)).thenReturn(Optional.of(groveEntity));
        lenient().when(keeper.release(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        lenient().when(keeper.smoke(any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        stubCommandRunner();
        return entity;
    }

    @Test
    void getBee_beeInAnotherGrove_isEmpty() {
        UUID beeId = UUID.randomUUID();
        beeEntityInAnotherGrove(beeId, BeeState.BUZZING, mock(BeeKeeper.class));

        assertThat(beeService.getBee(groveId, beeId)).isEmpty();
    }

    @Test
    void wake_beeInAnotherGrove_isEmptyAndDoesNotRelease() {
        UUID beeId = UUID.randomUUID();
        BeeKeeper keeper = mock(BeeKeeper.class);
        beeEntityInAnotherGrove(beeId, BeeState.HIBERNATING, keeper);

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    ((TransactionSynchronization) invocation.getArgument(0)).afterCommit();
                    return null;
                });

            Optional<Bee> result = beeService.wake(groveId, beeId);

            verify(keeper, after(300).never()).release(any(), any(), any());
            assertThat(result).isEmpty();
        }
    }

    @Test
    void smoke_beeInAnotherGrove_isEmptyAndDoesNotSmoke() {
        UUID beeId = UUID.randomUUID();
        BeeKeeper keeper = mock(BeeKeeper.class);
        BeeEntity entity = beeEntityInAnotherGrove(beeId, BeeState.BUZZING, keeper);

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    ((TransactionSynchronization) invocation.getArgument(0)).afterCommit();
                    return null;
                });

            Optional<Bee> result = beeService.smoke(groveId, beeId);

            verify(beeRepository, never()).save(any());
            verify(entity, never()).setState(any());
            verify(keeper, after(300).never()).smoke(any(), any());
            assertThat(result).isEmpty();
        }
    }

    @Test
    void listBees_returnsAllBeesForGrove() {
        BeeEntity entity1 = mock(BeeEntity.class);
        BeeEntity entity2 = mock(BeeEntity.class);
        Bee bee1 = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE));
        Bee bee2 = Bee.hatching(groveId, BeeSpec.of(BeeType.GEMINI));
        when(beeRepository.findByGroveId(groveId)).thenReturn(List.of(entity1, entity2));
        when(entity1.toModel()).thenReturn(bee1);
        when(entity2.toModel()).thenReturn(bee2);

        List<Bee> result = beeService.listBees(groveId);

        assertThat(result).hasSize(2);
    }

    @Test
    void wake_notHibernating_noOp() {
        BeeEntity entity = mock(BeeEntity.class);
        UUID beeId = UUID.randomUUID();
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE));
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        when(entity.toModel()).thenReturn(bee);

        Optional<Bee> result = beeService.wake(groveId, beeId);

        assertThat(result).isPresent();
        assertThat(result.get().state()).isEqualTo(BeeState.HATCHING);
        verify(beeRepository, never()).save(any());
    }

    @Test
    void wake_hibernating_callsRelease() {
        BeeEntity entity = mock(BeeEntity.class);
        UUID beeId = UUID.randomUUID();
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE))
            .withState(BeeState.HIBERNATING);
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        when(entity.toModel()).thenReturn(bee);

        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        GroveEntity groveEntity = mock(GroveEntity.class);
        lenient().when(groveEntity.plot()).thenReturn(plotOwnedBy(P));
        when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(keeper.release(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        stubCommandRunner();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    TransactionSynchronization sync = invocation.getArgument(0);
                    sync.afterCommit();
                    return null;
                });

            beeService.wake(groveId, beeId);

            verify(keeper, timeout(500)).release(eq(bee), any(CommandRunner.class), eq(VM_WORKSPACE));
        }
    }

    @Test
    void smoke_persistsSmokedState() {
        BeeEntity entity = mock(BeeEntity.class);
        UUID beeId = UUID.randomUUID();
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE))
            .withState(BeeState.BUZZING);
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        when(entity.toModel()).thenReturn(bee);

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    TransactionSynchronization sync = invocation.getArgument(0);
                    sync.afterCommit();
                    return null;
                });

            Optional<Bee> result = beeService.smoke(groveId, beeId);

            assertThat(result).isPresent();
            assertThat(result.get().state()).isEqualTo(BeeState.SMOKED);
            verify(beeRepository).save(any(BeeEntity.class));
        }
    }

    @Test
    void smoke_withRegisteredKeeper_callsSmokeCommand() {
        BeeEntity entity = mock(BeeEntity.class);
        UUID beeId = UUID.randomUUID();
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE))
            .withState(BeeState.BUZZING);
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        when(entity.toModel()).thenReturn(bee);

        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        GroveEntity groveEntity = mock(GroveEntity.class);
        lenient().when(groveEntity.plot()).thenReturn(plotOwnedBy(P));
        when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(keeper.smoke(any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        stubCommandRunner();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    TransactionSynchronization sync = invocation.getArgument(0);
                    sync.afterCommit();
                    return null;
                });

            beeService.smoke(groveId, beeId);

            verify(keeper, timeout(500)).smoke(eq(bee), any(CommandRunner.class));
        }
    }

    private void dormantGroveWithWitheredPlot() {
        GroveEntity groveEntity = mock(GroveEntity.class);
        lenient().when(groveEntity.getState()).thenReturn(GroveState.DORMANT);
        lenient().when(groveEntity.plot()).thenReturn(new VmPlot(UUID.randomUUID(), groveId, P, "vm-1",
            PlotState.WITHERED, Instant.now(), Instant.now(), "10.0.0.5", 22, List.of(), VmSpec.small()));
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
    }

    @Test
    void wake_onDormantGroveWithWitheredPlot_neverReachesTheStaleHost() {
        BeeEntity entity = mock(BeeEntity.class);
        UUID beeId = UUID.randomUUID();
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE)).withState(BeeState.HIBERNATING);
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        when(entity.toModel()).thenReturn(bee);
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        dormantGroveWithWitheredPlot();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            beeService.wake(groveId, beeId);

            tsm.verify(() -> TransactionSynchronizationManager.registerSynchronization(any()), never());
        }

        verifyNoInteractions(registry);
        verify(keeper, never()).release(any(), any(), any());
    }

    @Test
    void smoke_onDormantGroveWithWitheredPlot_neverReachesTheStaleHost() {
        BeeEntity entity = mock(BeeEntity.class);
        UUID beeId = UUID.randomUUID();
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE)).withState(BeeState.BUZZING);
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        when(entity.toModel()).thenReturn(bee);
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        dormantGroveWithWitheredPlot();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    ((TransactionSynchronization) invocation.getArgument(0)).afterCommit();
                    return null;
                });

            Optional<Bee> result = beeService.smoke(groveId, beeId);

            assertThat(result.orElseThrow().state()).isEqualTo(BeeState.SMOKED);
        }

        verifyNoInteractions(registry);
        verify(keeper, never()).smoke(any(), any());
    }

    @Test
    void hibernateAll_movesActiveBees_leavesSmoked() {
        BeeEntity hatching = beeEntityIn(BeeState.HATCHING);
        BeeEntity buzzing = beeEntityIn(BeeState.BUZZING);
        BeeEntity pollinating = beeEntityIn(BeeState.POLLINATING);
        BeeEntity hibernating = beeEntityIn(BeeState.HIBERNATING);
        BeeEntity smoked = beeEntityIn(BeeState.SMOKED);
        when(beeRepository.findByGroveId(groveId))
            .thenReturn(List.of(hatching, buzzing, pollinating, hibernating, smoked));

        beeService.hibernateAll(groveId);

        assertThat(hatching.getState()).isEqualTo(BeeState.HIBERNATING);
        assertThat(buzzing.getState()).isEqualTo(BeeState.HIBERNATING);
        assertThat(pollinating.getState()).isEqualTo(BeeState.HIBERNATING);
        assertThat(hibernating.getState()).isEqualTo(BeeState.HIBERNATING);
        assertThat(smoked.getState()).isEqualTo(BeeState.SMOKED);
        assertThat(List.of(hatching, buzzing, pollinating))
            .allSatisfy(e -> assertThat(e.getProcessId()).isNull());
        assertThat(hibernating.getProcessId()).isEqualTo("pid-HIBERNATING");
        assertThat(smoked.getProcessId()).isEqualTo("pid-SMOKED");

        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(3)).publishEvent(events.capture());
        assertThat(events.getAllValues()).allSatisfy(e -> {
            BeeStateChangedEvent event = (BeeStateChangedEvent) e;
            assertThat(event.groveId()).isEqualTo(groveId);
            assertThat(event.newState()).isEqualTo(BeeState.HIBERNATING);
        });
        assertThat(events.getAllValues())
            .extracting(e -> ((BeeStateChangedEvent) e).beeId())
            .containsExactlyInAnyOrder(hatching.getId(), buzzing.getId(), pollinating.getId());
        assertThat(events.getAllValues())
            .extracting(e -> ((BeeStateChangedEvent) e).previousState())
            .containsExactlyInAnyOrder(BeeState.HATCHING, BeeState.BUZZING, BeeState.POLLINATING);
        verify(beeRepository, times(3)).save(any());
    }

    private BeeEntity beeEntityIn(BeeState state) {
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE))
            .withState(state).withProcessId("pid-" + state);
        return BeeEntity.fromModel(bee);
    }

    @Test
    void publishAfterCommit_withNoActiveTransaction_publishesImmediately() {
        BeeStateChangedEvent event = BeeStateChangedEvent.of(
            UUID.randomUUID(), groveId, BeeState.HIBERNATING, BeeState.BUZZING);

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(TransactionSynchronizationManager::isSynchronizationActive).thenReturn(false);
            tsm.when(TransactionSynchronizationManager::isActualTransactionActive).thenReturn(false);

            beeService.publishAfterCommit(event);

            verify(eventPublisher).publishEvent(event);
            tsm.verify(() -> TransactionSynchronizationManager.registerSynchronization(any()), never());
        }
    }

    @Test
    void publishAfterCommit_withinATransaction_withholdsTheEventUntilCommit() {
        BeeStateChangedEvent event = BeeStateChangedEvent.of(
            UUID.randomUUID(), groveId, BeeState.HIBERNATING, BeeState.BUZZING);
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);

            beeService.publishAfterCommit(event);

            verify(eventPublisher, never()).publishEvent(any());
            assertThat(registered).hasSize(1);

            registered.get(0).afterCommit();

            verify(eventPublisher, times(1)).publishEvent(event);
        }
    }

    @Test
    void publishAfterCommit_publishesOnceWhenBothCallbacksRun() {
        BeeStateChangedEvent event = BeeStateChangedEvent.of(
            UUID.randomUUID(), groveId, BeeState.HIBERNATING, BeeState.BUZZING);
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);
            beeService.publishAfterCommit(event);

            registered.get(0).afterCommit();
            registered.get(0).afterCompletion(TransactionSynchronization.STATUS_COMMITTED);

            verify(eventPublisher, times(1)).publishEvent(event);
        }
    }

    @Test
    void publishAfterCommit_calledFromInsideAnotherAfterCommit_stillPublishesOnce() {
        BeeStateChangedEvent event = BeeStateChangedEvent.of(
            UUID.randomUUID(), groveId, BeeState.HIBERNATING, BeeState.BUZZING);
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);

            // An outer synchronization that calls the helper from its own afterCommit, which is
            // the shape the smoke path has.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    beeService.publishAfterCommit(event);
                }
            });
            assertThat(registered).hasSize(1);

            registered.get(0).afterCommit();

            // The helper registered a second synchronization from inside that callback. Spring
            // snapshots the list before invoking afterCommit, so this one only ever receives
            // afterCompletion -- fire exactly that, and nothing else.
            assertThat(registered).hasSize(2);
            registered.get(1).afterCompletion(TransactionSynchronization.STATUS_COMMITTED);

            verify(eventPublisher, times(1)).publishEvent(event);
        }
    }

    @Test
    void publishAfterCommit_onRollback_publishesNothing() {
        BeeStateChangedEvent event = BeeStateChangedEvent.of(
            UUID.randomUUID(), groveId, BeeState.HIBERNATING, BeeState.BUZZING);
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);
            beeService.publishAfterCommit(event);

            registered.get(0).afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

            verify(eventPublisher, never()).publishEvent(any());
        }
    }

    @Test
    void publishAfterCommit_whenAListenerThrows_doesNotPropagateToTheCaller() {
        BeeStateChangedEvent event = BeeStateChangedEvent.of(
            UUID.randomUUID(), groveId, BeeState.HIBERNATING, BeeState.BUZZING);
        doThrow(new IllegalStateException("listener blew up"))
            .when(eventPublisher).publishEvent(any(Object.class));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(TransactionSynchronizationManager::isSynchronizationActive).thenReturn(false);
            tsm.when(TransactionSynchronizationManager::isActualTransactionActive).thenReturn(false);

            assertThatNoException().isThrownBy(() -> beeService.publishAfterCommit(event));
        }
    }

    @Test
    void publishAfterCommit_deferredPath_whenAListenerThrows_doesNotPropagateToTheCaller() {
        BeeStateChangedEvent event = BeeStateChangedEvent.of(
            UUID.randomUUID(), groveId, BeeState.HIBERNATING, BeeState.BUZZING);
        doThrow(new IllegalStateException("listener blew up"))
            .when(eventPublisher).publishEvent(any(Object.class));
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);

            beeService.publishAfterCommit(event);

            assertThat(registered).hasSize(1);
            assertThatNoException().isThrownBy(() -> registered.get(0).afterCommit());
        }
    }

    @Test
    void publishAfterCommit_calledTwiceOnSameInstance_publishesBothEvents() {
        BeeStateChangedEvent firstEvent = BeeStateChangedEvent.of(
            UUID.randomUUID(), groveId, BeeState.HIBERNATING, BeeState.BUZZING);
        BeeStateChangedEvent secondEvent = BeeStateChangedEvent.of(
            UUID.randomUUID(), groveId, BeeState.BUZZING, BeeState.SMOKED);
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);

            beeService.publishAfterCommit(firstEvent);
            beeService.publishAfterCommit(secondEvent);

            assertThat(registered).hasSize(2);

            registered.get(0).afterCommit();
            registered.get(1).afterCommit();

            verify(eventPublisher, times(1)).publishEvent(firstEvent);
            verify(eventPublisher, times(1)).publishEvent(secondEvent);
        }
    }

    @Test
    void wake_hibernating_publishesBuzzingEvent() {
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE))
            .withState(BeeState.HIBERNATING);
        BeeEntity entity = mock(BeeEntity.class);
        when(beeRepository.findById(bee.id())).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        when(entity.toModel()).thenReturn(bee);

        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        GroveEntity groveEntity = mock(GroveEntity.class);
        lenient().when(groveEntity.plot()).thenReturn(plotOwnedBy(P));
        when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(keeper.release(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        stubCommandRunner();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    TransactionSynchronization sync = invocation.getArgument(0);
                    sync.afterCommit();
                    return null;
                });

            beeService.wake(bee.groveId(), bee.id());

            ArgumentCaptor<BeeStateChangedEvent> published =
                ArgumentCaptor.forClass(BeeStateChangedEvent.class);
            verify(eventPublisher, timeout(500)).publishEvent(published.capture());
            assertThat(published.getValue().beeId()).isEqualTo(bee.id());
            assertThat(published.getValue().newState()).isEqualTo(BeeState.BUZZING);
        }
    }

    @Test
    void removeBee_stoppedBee_deletesAndPublishesRemoval() {
        UUID beeId = UUID.randomUUID();
        when(beeRepository.deleteRemovable(eq(beeId), eq(groveId), any())).thenReturn(1);

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(TransactionSynchronizationManager::isSynchronizationActive).thenReturn(false);
            tsm.when(TransactionSynchronizationManager::isActualTransactionActive).thenReturn(false);

            assertThat(beeService.removeBee(groveId, beeId)).isTrue();

            ArgumentCaptor<BeeRemovedEvent> published = ArgumentCaptor.forClass(BeeRemovedEvent.class);
            verify(eventPublisher).publishEvent(published.capture());
            assertThat(published.getValue().beeId()).isEqualTo(beeId);
            assertThat(published.getValue().groveId()).isEqualTo(groveId);
        }
    }

    @Test
    void removeBee_stoppedBee_deferredPath_publishesAfterCommit() {
        UUID beeId = UUID.randomUUID();
        when(beeRepository.deleteRemovable(eq(beeId), eq(groveId), any())).thenReturn(1);
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);

            assertThat(beeService.removeBee(groveId, beeId)).isTrue();

            verify(eventPublisher, never()).publishEvent(any());
            assertThat(registered).hasSize(1);

            registered.get(0).afterCommit();

            ArgumentCaptor<BeeRemovedEvent> published = ArgumentCaptor.forClass(BeeRemovedEvent.class);
            verify(eventPublisher, times(1)).publishEvent(published.capture());
            assertThat(published.getValue().beeId()).isEqualTo(beeId);
            assertThat(published.getValue().groveId()).isEqualTo(groveId);
        }
    }

    @Test
    void removeBee_onlyOffersTheTwoStoppedStatesToTheDelete() {
        UUID beeId = UUID.randomUUID();
        when(beeRepository.deleteRemovable(eq(beeId), eq(groveId), any())).thenReturn(1);

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(TransactionSynchronizationManager::isSynchronizationActive).thenReturn(false);
            tsm.when(TransactionSynchronizationManager::isActualTransactionActive).thenReturn(false);
            beeService.removeBee(groveId, beeId);
        }

        ArgumentCaptor<Collection<BeeState>> states = ArgumentCaptor.forClass(Collection.class);
        verify(beeRepository).deleteRemovable(eq(beeId), eq(groveId), states.capture());
        assertThat(states.getValue())
            .containsExactlyInAnyOrder(BeeState.HIBERNATING, BeeState.SMOKED);
    }

    @Test
    void removeBee_noSuchBee_returnsFalseAndPublishesNothing() {
        UUID beeId = UUID.randomUUID();
        when(beeRepository.deleteRemovable(eq(beeId), eq(groveId), any())).thenReturn(0);
        when(beeRepository.findById(beeId)).thenReturn(Optional.empty());

        assertThat(beeService.removeBee(groveId, beeId)).isFalse();

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void removeBee_beeBelongsToAnotherGrove_returnsFalse() {
        UUID beeId = UUID.randomUUID();
        BeeEntity entity = mock(BeeEntity.class);
        when(beeRepository.deleteRemovable(eq(beeId), eq(groveId), any())).thenReturn(0);
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(UUID.randomUUID());

        assertThat(beeService.removeBee(groveId, beeId)).isFalse();

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void removeBee_runningBee_throwsIllegalStateNamingTheState() {
        UUID beeId = UUID.randomUUID();
        BeeEntity entity = mock(BeeEntity.class);
        when(beeRepository.deleteRemovable(eq(beeId), eq(groveId), any())).thenReturn(0);
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        when(entity.getState()).thenReturn(BeeState.BUZZING);

        assertThatThrownBy(() -> beeService.removeBee(groveId, beeId))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("BUZZING")
            .hasMessageContaining("HIBERNATING or SMOKED");

        verify(eventPublisher, never()).publishEvent(any());
    }

    private List<TransactionSynchronization> newSynchronizationSink() {
        return new ArrayList<>();
    }

    private void stubActiveTransaction(MockedStatic<TransactionSynchronizationManager> tsm,
                                       List<TransactionSynchronization> sink) {
        tsm.when(TransactionSynchronizationManager::isSynchronizationActive).thenReturn(true);
        tsm.when(TransactionSynchronizationManager::isActualTransactionActive).thenReturn(true);
        tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
            .thenAnswer(invocation -> {
                sink.add(invocation.getArgument(0));
                return null;
            });
    }

    @Test
    void commandRunner_dispatchesToPlotOwner() {
        GroveEntity groveEntity = mock(GroveEntity.class);
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
        when(groveEntity.plot()).thenReturn(new VmPlot(UUID.randomUUID(), groveId, OWNER, "vm-1",
            PlotState.ROOTED, Instant.now(), Instant.now(), "10.0.0.5", 2222, List.of(), VmSpec.small()));
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        lenient().when(keeper.install(any(), any(), any(), any())).thenReturn(new CompletableFuture<>());
        GroveProvider owner = mock(GroveProvider.class);
        Vine vine = mock(Vine.class);
        when(registry.provider(OWNER)).thenReturn(owner);
        when(owner.vine(any())).thenReturn(vine);
        when(vine.commands()).thenReturn(mock(CommandRunner.class));

        attachRunningCallbacks();

        verify(owner, timeout(500)).vine(any());
        verify(registry, never()).defaultInstance();
    }

    @Test
    void attach_resolvesTheCommandRunnerAfterCommit() {
        setupFlourishingGrove();
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        lenient().when(keeper.install(any(), any(), any(), any())).thenReturn(new CompletableFuture<>());
        CommandRunner before = stubCommandRunner();
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);
            beeService.attachBee(groveId, cultivatorId, new CreateBeeRequest(BeeType.CLAUDE_CODE, null, null));
            CommandRunner after = stubCommandRunner();

            registered.forEach(TransactionSynchronization::afterCommit);

            verify(keeper, timeout(500)).install(any(), any(), same(after), eq(VM_WORKSPACE));
            verify(keeper, never()).install(any(), any(), same(before), any());
        }
    }

    @Test
    void provisionBee_onAClosedProvider_reportsTheBeeFailed() throws Exception {
        setupFlourishingGrove();
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        CommandRunner runner = stubCommandRunner();
        when(runner.execute(any())).thenThrow(new RejectedExecutionException("closed"));
        when(keeper.install(any(), any(), any(), any())).thenAnswer(inv -> {
            inv.<CommandRunner>getArgument(2).execute("install");
            return CompletableFuture.completedFuture(inv.getArgument(0));
        });
        BeeEntity stored = mock(BeeEntity.class);
        when(beeRepository.findById(any())).thenReturn(Optional.of(stored));

        attachRunningCallbacks();

        verify(stored, timeout(500)).setState(BeeState.SMOKED);
        verify(keeper, never()).release(any(), any(), any());
    }

    @Test
    void vmPlot_rootIsTheProvidersWorkspacePath() {
        setupFlourishingGrove();
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        stubCommandRunner();
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE));
        when(keeper.install(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        when(keeper.release(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        when(beeRepository.findById(any())).thenReturn(Optional.of(mock(BeeEntity.class)));

        attachRunningCallbacks();

        verify(keeper, timeout(500)).install(any(), any(), any(), eq(VM_WORKSPACE));
        verify(keeper, timeout(2000)).release(any(), any(), eq(VM_WORKSPACE));
        verify(fruitRepository, never()).findByGroveId(any());
    }

    @Test
    void containerPlot_rootIsFruitWorkspaceFolder_andRunnerIsVine() {
        ContainerPlot plot = containerPlot();
        GroveEntity groveEntity = mock(GroveEntity.class);
        when(groveEntity.plot()).thenReturn(plot);
        when(groveEntity.getId()).thenReturn(groveId);
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
        FruitEntity fruit = mock(FruitEntity.class);
        when(fruit.toModel()).thenReturn(Fruit.bud(groveId, plot.id(), Seed.devcontainer().name("t").image("ubuntu").build())
            .withRemoteEnv("/workspaces/repo", "vscode"));
        when(fruitRepository.findByGroveId(groveId)).thenReturn(List.of(fruit));
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        GroveProvider provider = mock(GroveProvider.class);
        Vine vine = mock(Vine.class);
        CommandRunner vineRunner = mock(CommandRunner.class);
        when(registry.provider(any())).thenReturn(provider);
        when(provider.vine(plot)).thenReturn(vine);
        when(vine.commands()).thenReturn(vineRunner);
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE));
        when(keeper.install(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        when(keeper.release(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        when(beeRepository.findById(any())).thenReturn(Optional.of(mock(BeeEntity.class)));

        attachRunningCallbacks();

        verify(keeper, timeout(500)).install(any(), any(), same(vineRunner), eq("/workspaces/repo"));
        verify(keeper, timeout(2000)).release(any(), same(vineRunner), eq("/workspaces/repo"));
    }

    private void containerGroveWithoutFruit() {
        ContainerPlot plot = containerPlot();
        GroveEntity groveEntity = mock(GroveEntity.class);
        when(groveEntity.plot()).thenReturn(plot);
        when(groveEntity.getId()).thenReturn(groveId);
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
        when(fruitRepository.findByGroveId(groveId)).thenReturn(List.of());
    }

    @Test
    void containerPlot_withoutFruitWorkspace_throws() {
        containerGroveWithoutFruit();
        setupRegisteredKeeper(BeeType.CLAUDE_CODE);

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> beeService.attachBee(groveId, cultivatorId,
                new CreateBeeRequest(BeeType.CLAUDE_CODE, null, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("container grove has no fruit workspace yet");
            tsm.verify(() -> TransactionSynchronizationManager.registerSynchronization(any()), never());
        }
        verify(beeRepository, never()).save(any());
    }

    @Test
    void wake_containerPlotWithoutFruitWorkspace_throws() {
        BeeEntity entity = mock(BeeEntity.class);
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE)).withState(BeeState.HIBERNATING);
        when(beeRepository.findById(bee.id())).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(bee.groveId());
        when(entity.toModel()).thenReturn(bee);
        setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        containerGroveWithoutFruit();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> beeService.wake(bee.groveId(), bee.id()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("container grove has no fruit workspace yet");
            tsm.verify(() -> TransactionSynchronizationManager.registerSynchronization(any()), never());
        }
    }

    @Test
    void smoke_resolvesTheCommandRunnerAfterCommit() {
        BeeEntity entity = mock(BeeEntity.class);
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE)).withState(BeeState.BUZZING);
        when(beeRepository.findById(bee.id())).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(bee.groveId());
        when(entity.toModel()).thenReturn(bee);
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        when(keeper.smoke(any(), any())).thenReturn(CompletableFuture.completedFuture(bee));
        setupFlourishingGrove();
        CommandRunner before = stubCommandRunner();
        List<TransactionSynchronization> registered = newSynchronizationSink();

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            stubActiveTransaction(tsm, registered);
            beeService.smoke(bee.groveId(), bee.id());
            CommandRunner after = stubCommandRunner();

            List.copyOf(registered).forEach(TransactionSynchronization::afterCommit);

            verify(keeper, timeout(500)).smoke(eq(bee), same(after));
            verify(keeper, never()).smoke(any(), same(before));
        }
    }

    @Test
    void attachBee_cultivatorLaunchedKeeper_stopsAtHibernatingWithoutRelease() {
        setupFlourishingGrove();
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        when(keeper.launchedByCultivator()).thenReturn(true);
        stubCommandRunner();
        when(keeper.install(any(), any(), any(), any()))
            .thenAnswer(inv -> CompletableFuture.completedFuture(inv.getArgument(0)));
        BeeEntity stored = mock(BeeEntity.class);
        when(stored.getGroveId()).thenReturn(groveId);
        when(beeRepository.findById(any())).thenReturn(Optional.of(stored));

        attachRunningCallbacks();

        verify(stored, timeout(500)).setState(BeeState.HIBERNATING);
        verify(stored, after(300).never()).setState(BeeState.BUZZING);
        verify(keeper, never()).release(any(), any(), any());
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(events.capture());
        assertThat(events.getAllValues()).filteredOn(BeeStateChangedEvent.class::isInstance)
            .extracting(e -> ((BeeStateChangedEvent) e).newState())
            .containsExactly(BeeState.HIBERNATING);
    }

    @Test
    void wake_cultivatorLaunchedKeeper_returnsBeeUnchangedWithoutRelease() {
        BeeEntity entity = mock(BeeEntity.class);
        UUID beeId = UUID.randomUUID();
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE)).withState(BeeState.HIBERNATING);
        when(beeRepository.findById(beeId)).thenReturn(Optional.of(entity));
        when(entity.getGroveId()).thenReturn(groveId);
        when(entity.toModel()).thenReturn(bee);
        BeeKeeper keeper = setupRegisteredKeeper(BeeType.CLAUDE_CODE);
        when(keeper.launchedByCultivator()).thenReturn(true);

        Optional<Bee> result = beeService.wake(groveId, beeId);

        assertThat(result).contains(bee);
        verify(keeper, after(300).never()).release(any(), any(), any());
        verify(eventPublisher, never()).publishEvent(any(BeeStateChangedEvent.class));
        verifyNoInteractions(groveRepository);
    }

    private void attachRunningCallbacks() {
        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    ((TransactionSynchronization) invocation.getArgument(0)).afterCommit();
                    return null;
                });
            beeService.attachBee(groveId, cultivatorId, new CreateBeeRequest(BeeType.CLAUDE_CODE, null, null));
        }
    }

    private ContainerPlot containerPlot() {
        return new EngineContainerPlot(UUID.randomUUID(), groveId, P, "c-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), java.nio.file.Path.of("/tmp/ws"), ContainerRuntime.DOCKER,
            new ContainerSpec(2, 2048), null);
    }

    private VmPlot plotOwnedBy(UUID providerId) {
        return new VmPlot(UUID.randomUUID(), groveId, providerId, "vm-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), "10.0.0.5", 22, List.of(), VmSpec.small());
    }

    private void setupFlourishingGrove() {
        GroveEntity groveEntity = mock(GroveEntity.class);
        lenient().when(groveEntity.plot()).thenReturn(plotOwnedBy(P));
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(groveEntity));
        when(groveEntity.getState()).thenReturn(GroveState.FLOURISHING);
    }

    private BeeKeeper setupRegisteredKeeper(BeeType type) {
        BeeKeeper keeper = mock(BeeKeeper.class);
        when(beeKeeperRegistry.get(type)).thenReturn(Optional.of(keeper));
        return keeper;
    }
}
