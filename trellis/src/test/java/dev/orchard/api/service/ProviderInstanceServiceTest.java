package dev.orchard.api.service;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfigurationException;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.roots.entity.ProviderInstanceEntity;
import dev.orchard.roots.repository.ProviderInstanceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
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

    private ProviderInstanceService service;

    @BeforeEach
    void setUp() {
        service = new ProviderInstanceService(repository, registry);
    }

    @Test
    void create_bindsBeforeSaving_badConfigSavesNothing() {
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("workspaceRoot", "/tmp/plots");
        bad.put("engineUrl", null);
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
        when(repository.existsByName("local")).thenReturn(true);

        assertThatThrownBy(() -> service.create("local", "container", containerConfig()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("provider instance name 'local' already exists");

        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(registry);
    }

    @Test
    void create_dataIntegrityOnSave_becomesIllegalState() {
        when(repository.existsByName("local")).thenReturn(false);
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
        when(repository.existsByName("local")).thenReturn(false);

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
        when(repository.findById(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        when(repository.existsByNameAndIdNot("local", existing.id())).thenReturn(false);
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
        when(repository.findById(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));
        when(repository.existsByNameAndIdNot("taken", existing.id())).thenReturn(true);

        assertThatThrownBy(() -> service.update(existing.id(), "taken", "container", containerConfig()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("provider instance name 'taken' already exists");

        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(registry);
    }

    @Test
    void update_changedType_rejected() {
        ProviderInstance existing = stored("local");
        when(repository.findById(existing.id())).thenReturn(Optional.of(ProviderInstanceEntity.fromModel(existing)));

        assertThatThrownBy(() -> service.update(existing.id(), "local", "qemu-local", Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("type is immutable; create a new instance");

        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(registry);
    }

    @Test
    void update_absent_noSuchElement() {
        UUID id = UUID.randomUUID();
        when(repository.findById(id)).thenReturn(Optional.empty());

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
        when(repository.findById(existing.id())).thenReturn(Optional.of(entity));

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
        when(repository.findById(id)).thenReturn(Optional.empty());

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
    void onReady_putsEveryRow() {
        ProviderInstance first = stored("first");
        ProviderInstance second = stored("second");
        when(repository.findAll()).thenReturn(List.of(
            ProviderInstanceEntity.fromModel(first), ProviderInstanceEntity.fromModel(second)));

        service.onReady();

        verify(registry).put(first);
        verify(registry).put(second);
        verifyNoMoreInteractions(registry);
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
        return config;
    }
}
