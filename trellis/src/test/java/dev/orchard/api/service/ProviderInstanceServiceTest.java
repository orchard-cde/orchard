package dev.orchard.api.service;

import dev.orchard.api.event.ProviderInstanceChanged;
import dev.orchard.core.model.Grove;
import dev.orchard.core.model.GroveState;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.core.model.VmPlot;
import dev.orchard.nursery.ProviderConfigurationException;
import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.nursery.qemu.QemuConfig;
import dev.orchard.nursery.ProviderFactory;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.roots.entity.GroveEntity;
import dev.orchard.roots.entity.ProviderInstanceEntity;
import dev.orchard.roots.repository.GroveRepository;
import dev.orchard.roots.repository.ProviderInstanceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProviderInstanceServiceTest {

    @Mock private ProviderInstanceRepository repository;
    @Mock private ProviderInstanceRegistry registry;
    @Mock private GroveRepository groveRepository;
    @Mock private ApplicationEventPublisher eventPublisher;

    private ProviderInstanceService service;

    @BeforeEach
    void setUp() {
        service = new ProviderInstanceService(repository, registry, groveRepository, eventPublisher);
    }

    @Test
    void create_bindsBeforeSaving_badConfigSavesNothing() {
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("workspaceRoot", "/tmp/plots");
        bad.put("engineUrl", null);
        bad.put("machineTypeMapping", Map.of("2", Map.of("memoryMb", "4096")));
        bad.put("bogus", "x");

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> service.create("local", "container", bad))
                .isInstanceOf(ProviderConfigurationException.class)
                .hasMessageContaining("bogus");
            tsm.verifyNoInteractions();
        }

        verify(repository, never()).save(any());
        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(registry);
    }

    @Test
    void create_unknownType_400Message() {
        assertThatThrownBy(() -> service.create("local", "kubernetes", containerConfig()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unknown provider type 'kubernetes'");

        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(registry);
    }

    @Test
    void create_duplicateName_conflictAndNothingSaved() {
        when(repository.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("unique"));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> service.create("local", "container", containerConfig()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("provider instance name 'local' already exists");
            tsm.verifyNoInteractions();
        }

        verifyNoInteractions(registry);
    }

    @Test
    void create_registersAfterCommitOnly() {
        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            AtomicReference<TransactionSynchronization> captured = captureSynchronization(tsm);

            ProviderInstance created = service.create("local", "container", containerConfig());

            ArgumentCaptor<ProviderInstanceEntity> saved = ArgumentCaptor.forClass(ProviderInstanceEntity.class);
            verify(repository).saveAndFlush(saved.capture());
            assertThat(saved.getValue().toModel()).isEqualTo(created);
            assertThat(created.name()).isEqualTo("local");
            assertThat(created.type()).isEqualTo(ProviderType.CONTAINER);
            assertThat(created.config()).isEqualTo(containerConfig());
            verifyNoInteractions(registry);

            captured.get().afterCommit();

            verify(registry).put(created);
        }
    }

    @Test
    void update_sameName_succeeds() {
        ProviderInstance existing = stored("local");
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        Map<String, Object> newConfig = new LinkedHashMap<>(containerConfig());
        newConfig.put("workspaceRoot", "/srv/plots");

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            AtomicReference<TransactionSynchronization> captured = captureSynchronization(tsm);

            ProviderInstance updated = service.update(existing.id(), "local", "container", newConfig);

            assertThat(updated.id()).isEqualTo(existing.id());
            assertThat(updated.config()).containsEntry("workspaceRoot", "/srv/plots");
            assertThat(updated.createdAt()).isEqualTo(existing.createdAt());
            ArgumentCaptor<ProviderInstanceEntity> saved = ArgumentCaptor.forClass(ProviderInstanceEntity.class);
            verify(repository).saveAndFlush(saved.capture());
            assertThat(saved.getValue().toModel()).isEqualTo(updated);
            verifyNoInteractions(registry);

            captured.get().afterCommit();

            verify(registry).put(updated);
        }
    }

    @Test
    void update_duplicateName_conflict() {
        ProviderInstance existing = stored("local");
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        when(repository.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("unique"));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> service.update(existing.id(), "taken", "container", containerConfig()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("provider instance name 'taken' already exists");
            tsm.verifyNoInteractions();
        }

        verifyNoInteractions(registry);
    }

    @Test
    void update_changedType_rejected() {
        ProviderInstance existing = stored("local");
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));

        assertThatThrownBy(() -> service.update(existing.id(), "local", "qemu-local", Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("type is immutable; create a new instance");

        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(registry);
    }

    @Test
    void update_absent_noSuchElement() {
        UUID id = UUID.randomUUID();
        when(repository.findForUpdate(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.update(id, "local", "container", containerConfig()))
            .isInstanceOf(NoSuchElementException.class)
            .hasMessage("provider instance " + id + " not found");

        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(registry);
    }

    @Test
    void delete_removesFromRegistryAfterCommit() {
        ProviderInstance existing = stored("local");
        ProviderInstanceEntity entity = ProviderInstanceEntity.fromModel(existing);
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(entity));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            AtomicReference<TransactionSynchronization> captured = captureSynchronization(tsm);

            service.delete(existing.id());

            verify(repository).delete(entity);
            verifyNoInteractions(registry);

            captured.get().afterCommit();

            verify(registry).remove(existing.id());
        }
    }

    @Test
    void delete_absent_noSuchElement() {
        UUID id = UUID.randomUUID();
        when(repository.findForUpdate(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.delete(id))
            .isInstanceOf(NoSuchElementException.class)
            .hasMessage("provider instance " + id + " not found");

        verify(repository, never()).delete(any());
        verifyNoInteractions(registry);
    }

    @Test
    void get_absent_noSuchElement() {
        UUID id = UUID.randomUUID();
        when(repository.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get(id))
            .isInstanceOf(NoSuchElementException.class)
            .hasMessage("provider instance " + id + " not found");
    }

    @Test
    void list_sortedByName() {
        when(repository.findAll()).thenReturn(List.of(
            ProviderInstanceEntity.fromModel(stored("zeta")),
            ProviderInstanceEntity.fromModel(stored("alpha")),
            ProviderInstanceEntity.fromModel(stored("mid"))));

        assertThat(service.list()).extracting(ProviderInstance::name)
            .containsExactly("alpha", "mid", "zeta");
    }

    @Test
    void setDefault_demotesTheOldDefault_andAppliesBothToARealRegistryAfterCommit() {
        ProviderInstance oldDefault = stored("old").withDefault(true);
        ProviderInstance target = stored("target").withVersion(1);
        ProviderInstanceRegistry real = new ProviderInstanceRegistry(mock(ProviderFactory.class));
        real.put(oldDefault);
        real.put(target.withVersion(0));
        ProviderInstanceService realService =
            new ProviderInstanceService(repository, real, groveRepository, eventPublisher);
        when(repository.findAllForUpdate()).thenReturn(List.of(
            ProviderInstanceEntity.fromModel(oldDefault), ProviderInstanceEntity.fromModel(target)));
        when(repository.findDefaultIds()).thenReturn(List.of(oldDefault.id()));
        when(repository.demoteDefault()).thenReturn(1);
        ProviderInstanceEntity targetEntity = ProviderInstanceEntity.fromModel(target);
        when(repository.findById(target.id())).thenReturn(Optional.of(targetEntity));
        ProviderInstance demoted = oldDefault.withDefault(false).withVersion(oldDefault.version() + 1);
        when(repository.findById(oldDefault.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(demoted)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            AtomicReference<TransactionSynchronization> captured = captureSynchronization(tsm);

            ProviderInstance result = realService.setDefault(target.id());

            assertThat(result.id()).isEqualTo(target.id());
            assertThat(result.isDefault()).isTrue();
            InOrder order = inOrder(repository);
            order.verify(repository).findAllForUpdate();
            order.verify(repository).demoteDefault();
            order.verify(repository).saveAndFlush(targetEntity);
            assertThat(real.defaultInstance()).map(ProviderInstance::id).contains(oldDefault.id());

            captured.get().afterCommit();

            assertThat(real.defaultInstance()).map(ProviderInstance::id).contains(target.id());
            assertThat(real.get(oldDefault.id()).orElseThrow().isDefault()).isFalse();

            real.put(oldDefault.withDefault(true).withVersion(oldDefault.version() + 1));
            assertThat(real.defaultInstance()).map(ProviderInstance::id)
                .as("a late callback carrying the old promotion is stale and ignored")
                .contains(target.id());
            verifyNoInteractions(eventPublisher);
        }
    }

    @Test
    void setDefault_whenAlreadyDefault_isANoOp() {
        ProviderInstance current = stored("current").withDefault(true);
        when(repository.findAllForUpdate()).thenReturn(List.of(ProviderInstanceEntity.fromModel(current)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThat(service.setDefault(current.id())).isEqualTo(current);
            tsm.verifyNoInteractions();
        }

        verify(repository, never()).demoteDefault();
        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(registry, eventPublisher);
    }

    @Test
    void setDefault_unknownId_throwsNoSuchElement() {
        UUID id = UUID.randomUUID();
        when(repository.findAllForUpdate()).thenReturn(List.of(ProviderInstanceEntity.fromModel(stored("other"))));

        assertThatThrownBy(() -> service.setDefault(id))
            .isInstanceOf(NoSuchElementException.class)
            .hasMessage("provider instance " + id + " not found");

        verify(repository, never()).demoteDefault();
        verifyNoInteractions(registry);
    }

    @Test
    void delete_ofTheDefault_throwsIllegalState() {
        ProviderInstance current = stored("current").withDefault(true);
        when(repository.findForUpdate(current.id()))
            .thenReturn(Optional.of(ProviderInstanceEntity.fromModel(current)));

        assertThatThrownBy(() -> service.delete(current.id()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("provider instance is the default; make another instance the default first");

        verify(repository, never()).delete(any());
        verifyNoInteractions(registry);
    }

    @Test
    void delete_withANonClearedGroveOnTheInstance_throwsIllegalStateNamingTheCount() {
        ProviderInstance existing = stored("local");
        when(repository.findForUpdate(existing.id()))
            .thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        when(groveRepository.findAll()).thenReturn(List.of(
            grove(existing.id(), GroveState.FLOURISHING),
            grove(existing.id(), GroveState.DORMANT),
            grove(existing.id(), GroveState.CLEARED),
            grove(UUID.randomUUID(), GroveState.FLOURISHING)));

        assertThatThrownBy(() -> service.delete(existing.id()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("provider instance owns 2 grove(s) that are not CLEARED");

        verify(repository, never()).delete(any());
        verifyNoInteractions(registry);
    }

    @Test
    void delete_withOnlyClearedGroves_succeeds() {
        ProviderInstance existing = stored("local");
        ProviderInstanceEntity entity = ProviderInstanceEntity.fromModel(existing);
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(entity));
        when(groveRepository.findAll()).thenReturn(List.of(
            grove(existing.id(), GroveState.CLEARED),
            grove(UUID.randomUUID(), GroveState.FLOURISHING)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            AtomicReference<TransactionSynchronization> captured = captureSynchronization(tsm);

            service.delete(existing.id());

            verify(repository).delete(entity);
            captured.get().afterCommit();
            verify(registry).remove(existing.id());
        }
    }

    @Test
    void update_publishesProviderInstanceChangedAfterCommit() {
        ProviderInstance existing = stored("local");
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            AtomicReference<TransactionSynchronization> captured = captureSynchronization(tsm);

            ProviderInstance updated = service.update(existing.id(), "renamed", "container", containerConfig());

            verifyNoInteractions(registry, eventPublisher);

            captured.get().afterCommit();

            InOrder order = inOrder(registry, eventPublisher);
            order.verify(registry).put(updated);
            order.verify(eventPublisher).publishEvent(new ProviderInstanceChanged(existing.id()));
        }
    }

    @Test
    void update_containerEngineUrlChange_withLiveGroves_throwsIllegalState() {
        ProviderInstance existing = stored("local");
        Map<String, Object> changed = containerConfig();
        changed.put("engineUrl", "tcp://other:2375");
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        when(groveRepository.findAll()).thenReturn(List.of(grove(existing.id(), GroveState.FLOURISHING)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> service.update(existing.id(), "local", "container", changed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("engineUrl cannot change while the instance owns groves");
            tsm.verifyNoInteractions();
        }

        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void update_ec2RegionChange_withLiveGroves_throwsIllegalState() {
        ProviderInstance existing = ProviderInstance.create("aws", ProviderType.AWS_EC2, ec2Config("us-east-1"));
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        when(groveRepository.findAll()).thenReturn(List.of(grove(existing.id(), GroveState.DORMANT)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> service.update(existing.id(), "aws", "aws-ec2", ec2Config("eu-west-1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("region cannot change while the instance owns groves");
            tsm.verifyNoInteractions();
        }

        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void update_nonRelocatingChange_withLiveGroves_succeeds() {
        ProviderInstance existing = stored("local");
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            captureSynchronization(tsm);

            ProviderInstance updated = service.update(existing.id(), "renamed", "container", containerConfig());

            assertThat(updated.name()).isEqualTo("renamed");
        }
        verify(groveRepository, never()).findAll();
    }

    @Test
    void update_qemuVmStoragePathChange_withLiveGroves_throwsIllegalState() {
        ProviderInstance existing = ProviderInstance.create("vm", ProviderType.QEMU_LOCAL,
            qemuConfig("/srv/old"));
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        when(groveRepository.findAll()).thenReturn(List.of(grove(existing.id(), GroveState.DORMANT)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> service.update(existing.id(), "vm", "qemu-local",
                    qemuConfig("/srv/new")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("vmStoragePath cannot change while the instance owns groves");
            tsm.verifyNoInteractions();
        }

        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(registry, eventPublisher);
    }

    @Test
    void update_qemuVmStoragePathChange_withNoGroves_succeeds() {
        ProviderInstance existing = ProviderInstance.create("vm", ProviderType.QEMU_LOCAL,
            qemuConfig("/srv/old"));
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        when(groveRepository.findAll()).thenReturn(List.of(grove(existing.id(), GroveState.CLEARED)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            AtomicReference<TransactionSynchronization> captured = captureSynchronization(tsm);

            ProviderInstance updated = service.update(existing.id(), "vm", "qemu-local",
                qemuConfig("/srv/new"));

            assertThat(updated.config()).containsEntry("vmStoragePath", "/srv/new");
            captured.get().afterCommit();
            verify(registry).put(updated);
        }
    }

    @Test
    void update_racingDelete_surfacesOptimisticLockingFailure() {
        ProviderInstance existing = stored("local");
        when(repository.findForUpdate(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        when(repository.saveAndFlush(any()))
            .thenThrow(new ObjectOptimisticLockingFailureException(ProviderInstanceEntity.class, existing.id()));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> service.update(existing.id(), "local", "container", containerConfig()))
                .isInstanceOf(OptimisticLockingFailureException.class);
            tsm.verifyNoInteractions();
        }

        verifyNoInteractions(registry, eventPublisher);
    }

    private static GroveEntity grove(UUID providerId, GroveState state) {
        Grove grove = Grove.plant(UUID.randomUUID(), "g", "https://example.com/r.git", "main");
        return GroveEntity.fromModel(grove
            .withPlot(VmPlot.germinate(grove.id(), providerId, SeedlingSpec.of("small", PlotSizes.DEFAULT.small(), null)))
            .withState(state));
    }

    private static AtomicReference<TransactionSynchronization> captureSynchronization(
            MockedStatic<TransactionSynchronizationManager> tsm) {
        AtomicReference<TransactionSynchronization> captured = new AtomicReference<>();
        tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
            .thenAnswer(invocation -> {
                captured.set(invocation.getArgument(0));
                return null;
            });
        return captured;
    }

    private static ProviderInstance stored(String name) {
        return ProviderInstance.create(name, ProviderType.CONTAINER, containerConfig());
    }

    private static Map<String, Object> containerConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("workspaceRoot", "/tmp/plots");
        config.put("engineUrl", null);
        config.put("machineTypeMapping", Map.of("2", Map.of("memoryMb", "4096")));
        return config;
    }

    private static Map<String, Object> ec2Config(String region) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("region", region);
        config.put("amiId", "ami-1");
        config.put("keyPairName", "kp");
        config.put("securityGroupId", "sg-1");
        config.put("subnetId", "subnet-1");
        config.put("machineTypeMapping", null);
        config.put("ipMode", "AUTO");
        config.put("sshKeyPath", "/tmp/key");
        return config;
    }

    private static Map<String, Object> qemuConfig(String vmStoragePath) {
        Map<String, Object> config = new LinkedHashMap<>(ProviderConfigurations.toConfig(QemuConfig.platformDefaults()));
        config.put("vmStoragePath", vmStoragePath);
        return config;
    }
}
