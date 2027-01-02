package org.orchard.api.service;

import org.orchard.api.dto.CreateGroveRequest;
import org.orchard.api.event.GroveStateChangedEvent;
import org.orchard.core.model.*;
import org.orchard.harvest.PlotSerializer;
import org.orchard.nursery.DevcontainerCli;
import org.orchard.nursery.DevcontainerCliConfig;
import org.orchard.nursery.FruitGrower;
import org.orchard.nursery.GroveProvider;
import org.orchard.nursery.ProviderInstanceRegistry;
import org.orchard.vine.CommandRunner;
import org.orchard.vine.ExecTarget;
import org.orchard.vine.LocalCommandRunner;
import org.orchard.vine.Vine;
import org.orchard.roots.entity.FruitEntity;
import org.orchard.roots.entity.GroveEntity;
import org.orchard.roots.repository.FruitRepository;
import org.orchard.roots.repository.GroveRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.util.function.Consumer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class GroveServiceTest {

    @Mock private GroveRepository groveRepository;
    @Mock private FruitRepository fruitRepository;
    @Mock private ProviderInstanceRegistry registry;
    @Mock private ProviderInstanceService providerInstanceService;
    @Mock private CultivatorService cultivatorService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private SshPublicKeyService sshPublicKeyService;
    @Mock private GroveProvider defaultProvider;
    @Mock private GroveProvider ownerProvider;
    @Mock private BeeService beeService;
    @Mock private PlatformTransactionManager transactionManager;
    @Mock private SecretInjector secretInjector;
    @Mock private SecretService secretService;
    @Mock private AcornService acornService;

    private static final UUID DEFAULT_ID = UUID.fromString("0d3f2a1b-4c5d-4e6f-8a7b-9c0d1e2f3a4b");
    private static final UUID OWNER_ID = UUID.fromString("1e4a3b2c-5d6e-4f70-8b9c-0d1e2f3a4b5c");
    private static final UUID P_ID = UUID.fromString("2f5b4c3d-6e7f-4081-9cad-1e2f3a4b5c6d");
    private static final UUID GONE_ID = UUID.fromString("3a6c5d4e-7f80-4192-adbe-2f3a4b5c6d7e");
    private static final ProviderInstance DEFAULT_INSTANCE = new ProviderInstance(DEFAULT_ID, "test-default",
        ProviderType.QEMU_LOCAL, java.util.Map.of(), true, 1, Instant.EPOCH, Instant.EPOCH);

    private GroveService groveService;

    @BeforeEach
    void setUp() {
        groveService = new GroveService(
            groveRepository, fruitRepository, registry, providerInstanceService,
            new DevcontainerCliConfig("0.87.0", 0, 0),
            cultivatorService, eventPublisher, sshPublicKeyService,
            beeService, new TransactionTemplate(transactionManager), secretInjector, secretService, acornService
        );
        lenient().when(providerInstanceService.resolveForPlant(any())).thenReturn(DEFAULT_INSTANCE);
        lenient().when(registry.provider(DEFAULT_ID)).thenReturn(defaultProvider);
        lenient().when(registry.provider(OWNER_ID)).thenReturn(ownerProvider);
        lenient().when(registry.get(DEFAULT_ID)).thenReturn(Optional.of(DEFAULT_INSTANCE));
        lenient().when(registry.get(OWNER_ID)).thenReturn(Optional.of(new ProviderInstance(OWNER_ID, "owner",
            ProviderType.QEMU_LOCAL, java.util.Map.of(), false, 1, Instant.EPOCH, Instant.EPOCH)));
        lenient().when(defaultProvider.sizes()).thenReturn(PlotSizes.DEFAULT);
        lenient().when(defaultProvider.reserve(any(), any())).thenAnswer(inv ->
            VmPlot.germinate(inv.getArgument(0), DEFAULT_ID, inv.getArgument(1)));
        lenient().when(ownerProvider.inspect(any())).thenAnswer(inv ->
            CompletableFuture.completedFuture(inv.getArgument(0)));
    }

    @Test
    void plantGrove_createsGroveInPlantingState() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            UUID cultivatorId = UUID.randomUUID();
            var request = new CreateGroveRequest("https://github.com/user/my-repo", "main", null, null, null);

            Grove result = groveService.plantGrove(cultivatorId, request);

            assertThat(result.state()).isEqualTo(GroveState.PLANTING);
            assertThat(result.cultivatorId()).isEqualTo(cultivatorId);
            assertThat(result.repositoryUrl()).isEqualTo("https://github.com/user/my-repo");
            assertThat(result.branch()).isEqualTo("main");
        }
    }

    @Test
    void plantGrove_autoGeneratesNameFromRepoUrl() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            UUID cultivatorId = UUID.randomUUID();
            var request = new CreateGroveRequest("https://github.com/user/my-repo.git", "develop", null, null, null);

            Grove result = groveService.plantGrove(cultivatorId, request);

            assertThat(result.name()).isEqualTo("my-repo-develop");
        }
    }

    @Test
    void plantGrove_usesProvidedName() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            UUID cultivatorId = UUID.randomUUID();
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", "custom-name", null, null);

            Grove result = groveService.plantGrove(cultivatorId, request);

            assertThat(result.name()).isEqualTo("custom-name");
        }
    }

    @Test
    void plantGrove_defaultsToSmallMachineSize() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            UUID cultivatorId = UUID.randomUUID();
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", null, null, null);

            Grove result = groveService.plantGrove(cultivatorId, request);

            assertThat(result.plot()).isNotNull();
            assertThat(((VmPlot) result.plot()).spec()).isEqualTo(VmSpec.small());
        }
    }

    @Test
    void plantGrove_respectsMediumMachineSize() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            UUID cultivatorId = UUID.randomUUID();
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", null, "medium", null);

            Grove result = groveService.plantGrove(cultivatorId, request);

            assertThat(((VmPlot) result.plot()).spec()).isEqualTo(VmSpec.medium());
        }
    }

    @Test
    void plantGrove_respectsLargeMachineSize() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            UUID cultivatorId = UUID.randomUUID();
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", null, "large", null);

            Grove result = groveService.plantGrove(cultivatorId, request);

            assertThat(((VmPlot) result.plot()).spec()).isEqualTo(VmSpec.large());
        }
    }

    @Test
    void plantGrove_takesTierResourcesFromTheDefaultProvidersCatalogue() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            when(defaultProvider.sizes()).thenReturn(new PlotSizes() {
                @Override
                public PlotResources medium() {
                    return new PlotResources(6, 6000, 60);
                }
            });
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", null, "medium", "ttyS1");

            groveService.plantGrove(UUID.randomUUID(), request);

            ArgumentCaptor<SeedlingSpec> captor = ArgumentCaptor.forClass(SeedlingSpec.class);
            verify(defaultProvider).reserve(any(), captor.capture());
            assertThat(captor.getValue()).isEqualTo(new SeedlingSpec("medium", 6, 6000, 60, "ttyS1"));
        }
    }

    @Test
    void plantGrove_unknownMachineSize_fallsBackToSmall() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", null, "unknown", "ttyS1");

            groveService.plantGrove(UUID.randomUUID(), request);

            ArgumentCaptor<SeedlingSpec> captor = ArgumentCaptor.forClass(SeedlingSpec.class);
            verify(defaultProvider).reserve(any(), captor.capture());
            assertThat(captor.getValue()).isEqualTo(new SeedlingSpec("small", 2, 4096, 50, "ttyS1"));
        }
    }

    @Test
    void plantGrove_callsEnsureCultivator() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            UUID cultivatorId = UUID.randomUUID();
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", null, null, null);

            groveService.plantGrove(cultivatorId, request);

            verify(cultivatorService).ensureCultivator(cultivatorId);
        }
    }

    @Test
    void plantGrove_savesGroveEntity() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            UUID cultivatorId = UUID.randomUUID();
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", null, null, null);

            groveService.plantGrove(cultivatorId, request);

            ArgumentCaptor<GroveEntity> captor = ArgumentCaptor.forClass(GroveEntity.class);
            verify(groveRepository).save(captor.capture());
            assertThat(captor.getValue().getState()).isEqualTo(GroveState.PLANTING);
            assertThat(captor.getValue().getCultivatorId()).isEqualTo(cultivatorId);
        }
    }

    @Test
    void plantGrove_createsPlotInGerminatingState() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            UUID cultivatorId = UUID.randomUUID();
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", null, null, null);

            Grove result = groveService.plantGrove(cultivatorId, request);

            assertThat(result.plot()).isNotNull();
            assertThat(result.plot().state()).isEqualTo(PlotState.GERMINATING);
            assertThat(result.plot().groveId()).isEqualTo(result.id());
        }
    }

    @Test
    void getGrove_returnsGroveWhenFound() {
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        GroveEntity entity = GroveEntity.fromModel(
            withGerminatingPlot(Grove.plant(cultivatorId, "test", "https://github.com/user/repo", "main"))
                .withState(GroveState.PLANTING)
        );
        when(groveRepository.findById(groveId)).thenReturn(Optional.of(entity));
        when(fruitRepository.findByGroveId(any())).thenReturn(List.of());

        Optional<Grove> result = groveService.getGrove(groveId);

        assertThat(result).isPresent();
    }

    @Test
    void getGrove_returnsEmptyWhenNotFound() {
        when(groveRepository.findById(any())).thenReturn(Optional.empty());

        assertThat(groveService.getGrove(UUID.randomUUID())).isEmpty();
    }

    @Test
    void getGrovesForCultivator_excludesClearedByDefault() {
        UUID cultivatorId = UUID.randomUUID();
        GroveEntity entity = GroveEntity.fromModel(
            withGerminatingPlot(Grove.plant(cultivatorId, "test", "https://github.com/user/repo", "main"))
        );
        when(groveRepository.findByCultivatorIdAndStateNotIn(cultivatorId, List.of(GroveState.CLEARED)))
            .thenReturn(List.of(entity));
        when(fruitRepository.findByGroveId(any())).thenReturn(List.of());

        List<Grove> result = groveService.getGrovesForCultivator(cultivatorId);

        assertThat(result).hasSize(1);
        verify(groveRepository).findByCultivatorIdAndStateNotIn(cultivatorId, List.of(GroveState.CLEARED));
        verify(groveRepository, never()).findByCultivatorId(cultivatorId);
    }

    @Test
    void getGrovesForCultivator_includesClearedWhenRequested() {
        UUID cultivatorId = UUID.randomUUID();
        GroveEntity activeEntity = GroveEntity.fromModel(
            withGerminatingPlot(Grove.plant(cultivatorId, "active", "https://github.com/user/repo", "main"))
        );
        GroveEntity clearedEntity = GroveEntity.fromModel(
            withGerminatingPlot(Grove.plant(cultivatorId, "cleared", "https://github.com/user/repo", "main"))
                .withState(GroveState.CLEARED)
        );
        when(groveRepository.findByCultivatorId(cultivatorId))
            .thenReturn(List.of(activeEntity, clearedEntity));
        when(fruitRepository.findByGroveId(any())).thenReturn(List.of());

        List<Grove> result = groveService.getGrovesForCultivator(cultivatorId, true);

        assertThat(result).hasSize(2);
        verify(groveRepository).findByCultivatorId(cultivatorId);
        verify(groveRepository, never()).findByCultivatorIdAndStateNotIn(any(), any());
    }

    @Test
    void getGrovesForCultivator_returnsEmptyListWhenNone() {
        UUID cultivatorId = UUID.randomUUID();
        when(groveRepository.findByCultivatorIdAndStateNotIn(cultivatorId, List.of(GroveState.CLEARED)))
            .thenReturn(List.of());

        List<Grove> result = groveService.getGrovesForCultivator(cultivatorId);

        assertThat(result).isEmpty();
    }

    @Test
    void updateGroveState_savesEntity() {
        Grove grove = Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main");
        when(groveRepository.findById(grove.id())).thenReturn(Optional.empty());

        groveService.updateGroveState(grove);

        verify(groveRepository).save(any(GroveEntity.class));
    }

    @Test
    void updateGroveState_publishesEventOnStateChange() {
        Grove grove = Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main")
            .withState(GroveState.PLANTING);

        GroveEntity existingEntity = GroveEntity.fromModel(grove.withState(GroveState.PREPARING));
        when(groveRepository.findById(grove.id())).thenReturn(Optional.of(existingEntity));

        groveService.updateGroveState(grove);

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue()).isInstanceOf(GroveStateChangedEvent.class);
        GroveStateChangedEvent event = (GroveStateChangedEvent) eventCaptor.getValue();
        assertThat(event.previousState()).isEqualTo(GroveState.PREPARING);
        assertThat(event.newState()).isEqualTo(GroveState.PLANTING);
    }

    @Test
    void updateGroveState_doesNotPublishEventWhenStateUnchanged() {
        Grove grove = Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main")
            .withState(GroveState.PLANTING);

        GroveEntity existingEntity = GroveEntity.fromModel(grove);
        when(groveRepository.findById(grove.id())).thenReturn(Optional.of(existingEntity));

        groveService.updateGroveState(grove);

        verify(eventPublisher, never()).publishEvent(any());
    }

    // cloud-init status classification (issue #113)
    // The previous waitForCloudInit used `status.contains("done") || contains("not available")`,
    // which mistook a *failed* or unreadable cloud-init for completion and then surfaced the
    // missing devcontainer CLI downstream as a confusing `devcontainer: command not found`.

    @Test
    void classifyCloudInitStatus_treatsErrorAsFailed() {
        assertThat(GroveService.classifyCloudInitStatus("status: error"))
            .isEqualTo(GroveService.CloudInitStatus.FAILED);
    }

    @Test
    void classifyCloudInitStatus_treatsDoneAsDone() {
        assertThat(GroveService.classifyCloudInitStatus("status: done"))
            .isEqualTo(GroveService.CloudInitStatus.DONE);
    }

    @Test
    void classifyCloudInitStatus_treatsDegradedDoneAsDone() {
        // Terminal-but-degraded: cloud-init finished; let verifyDevcontainerCli be the authority.
        assertThat(GroveService.classifyCloudInitStatus("status: degraded done"))
            .isEqualTo(GroveService.CloudInitStatus.DONE);
    }

    @Test
    void classifyCloudInitStatus_treatsRunningAsInProgress() {
        assertThat(GroveService.classifyCloudInitStatus("status: running"))
            .isEqualTo(GroveService.CloudInitStatus.IN_PROGRESS);
    }

    @Test
    void classifyCloudInitStatus_treatsNotRunAsInProgress() {
        assertThat(GroveService.classifyCloudInitStatus("status: not run"))
            .isEqualTo(GroveService.CloudInitStatus.IN_PROGRESS);
    }

    @Test
    void classifyCloudInitStatus_treatsEmptyOrUnreadableSnapshotAsInProgress() {
        // `cloud-init status` not yet answerable early in boot — must NOT be read as "done".
        assertThat(GroveService.classifyCloudInitStatus(""))
            .isEqualTo(GroveService.CloudInitStatus.IN_PROGRESS);
    }

    // provisionGrove: registered SSH keys baked into the VM plot

    @Test
    void plantGrove_reservesOnDefaultProvider() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            var request = new CreateGroveRequest("https://github.com/user/repo", "main", null, null, null);

            Grove result = groveService.plantGrove(UUID.randomUUID(), request);

            verify(defaultProvider).reserve(any(), any());
            assertThat(result.plot().providerId()).isEqualTo(DEFAULT_ID);
            ArgumentCaptor<GroveEntity> saved = ArgumentCaptor.forClass(GroveEntity.class);
            verify(groveRepository).save(saved.capture());
            assertThat(saved.getValue().plot().providerId()).isEqualTo(DEFAULT_ID);
        }
    }

    @Test
    void provisionGrove_dispatchesToPlotOwner() throws Exception {
        Grove grove = Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main")
            .withPlot(VmPlot.germinate(UUID.randomUUID(), OWNER_ID, SeedlingSpec.from(VmSpec.small())));
        when(sshPublicKeyService.listForCultivator(any())).thenReturn(List.of());
        CommandRunner runner = mock(CommandRunner.class);
        when(ownerProvider.host(any())).thenReturn(runner);
        when(ownerProvider.workspacePath(any())).thenReturn("/workspace");
        when(ownerProvider.plantSubstrate(any())).thenAnswer(inv ->
            CompletableFuture.completedFuture(((Plot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        when(ownerProvider.growFruit(any(), any())).thenAnswer(inv ->
            CompletableFuture.completedFuture(((Fruit) inv.getArgument(1)).withState(FruitState.RIPE)));
        when(runner.execute(any())).thenReturn("status: done", "abc123", "yes");

        groveService.provisionGrove(grove, SeedSpec.AUTO);

        verify(ownerProvider).plantSubstrate(any());
        verify(ownerProvider, atLeastOnce()).host(any());
        verify(ownerProvider).growFruit(any(), any());
        verifyNoInteractions(defaultProvider);
    }

    private static final String HOSTILE_BRANCH = "main;touch /tmp/pwned";
    private static final String HOSTILE_URL = "https://x/y.git$(id)";

    private List<String> provisionRecording(Plot plot, String repoUrl, String branch, String ws,
                                            CommandRunner runner) throws Exception {
        return provisionRecording(plot, repoUrl, branch, ws, runner, "yes");
    }

    private List<String> provisionRecording(Plot plot, String repoUrl, String branch, String ws,
                                            CommandRunner runner, String configExists) throws Exception {
        return provisionRecording(plot, repoUrl, branch, ws, runner, configExists, UUID.randomUUID());
    }

    private List<String> provisionRecording(Plot plot, String repoUrl, String branch, String ws,
                                            CommandRunner runner, String configExists, UUID cultivatorId)
            throws Exception {
        List<String> commands = new java.util.ArrayList<>();
        org.mockito.stubbing.Answer<String> record = inv -> {
            String command = inv.getArgument(0);
            commands.add(command);
            if (command.contains("cloud-init status")) return "status: done";
            if (command.contains("rev-parse")) return "abc123";
            if (command.startsWith("test -f")) return configExists;
            return "";
        };
        when(runner.execute(any())).thenAnswer(record);
        lenient().when(runner.execute(anyString(), anyLong())).thenAnswer(record);
        lenient().when(runner.execute(anyString(), any(byte[].class), anyLong())).thenAnswer(record);
        when(ownerProvider.host(any())).thenReturn(runner);
        when(ownerProvider.workspacePath(any())).thenReturn(ws);
        when(ownerProvider.plantSubstrate(any())).thenAnswer(inv ->
            CompletableFuture.completedFuture(((Plot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        when(ownerProvider.growFruit(any(), any())).thenAnswer(inv ->
            CompletableFuture.completedFuture(((Fruit) inv.getArgument(1)).withState(FruitState.RIPE)));
        Grove grove = Grove.plant(cultivatorId, "test", repoUrl, branch).withPlot(plot);
        lenient().when(sshPublicKeyService.listForCultivator(any())).thenReturn(List.of());

        groveService.provisionGrove(grove, SeedSpec.AUTO);
        return commands;
    }

    private static Plot containerPlot() {
        return new EngineContainerPlot(UUID.randomUUID(), UUID.randomUUID(), OWNER_ID, null,
            PlotState.GERMINATING, Instant.now(), null, java.nio.file.Path.of("/h/ws"),
            ContainerRuntime.DOCKER, new ContainerSpec(2, 2048), null);
    }

    private static Plot vmPlot() {
        return VmPlot.germinate(UUID.randomUUID(), OWNER_ID, SeedlingSpec.from(VmSpec.small()));
    }

    @Test
    void provision_acornFailingToStart_blightsTheGrove() throws Exception {
        org.mockito.Mockito.doThrow(new IllegalStateException("acorn died"))
            .when(acornService).start(any(), any(), any());

        provisionRecording(containerPlot(), "https://github.com/user/repo", "main", "/h/ws",
            mock(CommandRunner.class));

        assertThat(lastSavedGrove().getState()).isEqualTo(GroveState.BLIGHTED);
    }

    /** A grove host holding one devcontainer.json; {@code tempDirectory} null means none can be made. */
    private static CommandRunner devcontainerHost(String devcontainerJson, String tempDirectory) {
        return new CommandRunner() {
            @Override
            public String execute(String c) throws IOException {
                if (c.startsWith("mktemp")) {
                    if (tempDirectory == null) {
                        throw new IOException("mktemp: Read-only file system");
                    }
                    return tempDirectory;
                }
                if (c.contains("rev-parse")) {
                    return "abc123";
                }
                return c.startsWith("test -f") ? "yes" : "";
            }

            @Override
            public String execute(String c, long timeoutSeconds) throws IOException {
                return execute(c);
            }

            @Override
            public String execute(String c, byte[] stdin, long timeoutSeconds) {
                return "";
            }

            @Override
            public Optional<String> readFile(String p) {
                return p.endsWith("/.devcontainer/devcontainer.json")
                    ? Optional.of(devcontainerJson) : Optional.empty();
            }

            @Override
            public void executeStreaming(String c, Consumer<String> consumer, long timeoutSeconds) {
                consumer.accept("{\"outcome\":\"success\",\"containerId\":\"abc123\"}");
            }
        };
    }

    /** Plants through the real devcontainer path, with the target the plot's provider would build. */
    private GroveState plantThroughDevcontainerCli(ContainerRuntime runtime, boolean acornEnabled,
                                                   String devcontainerJson, String tempDirectory) {
        CommandRunner host = devcontainerHost(devcontainerJson, tempDirectory);
        var grower = new FruitGrower(new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 0, 0)), true, null);
        when(ownerProvider.host(any())).thenReturn(host);
        when(ownerProvider.workspacePath(any())).thenReturn("/h/ws");
        when(ownerProvider.plantSubstrate(any())).thenAnswer(inv ->
            CompletableFuture.completedFuture(((Plot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        when(ownerProvider.growFruit(any(), any())).thenAnswer(inv -> grower.grow(
            new ExecTarget(host, "/h/ws", ((Plot) inv.getArgument(0)).id(), runtime, acornEnabled),
            inv.getArgument(1)));
        lenient().when(sshPublicKeyService.listForCultivator(any())).thenReturn(List.of());

        groveService.provisionGrove(Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main")
            .withPlot(containerPlot()), SeedSpec.AUTO);
        return lastSavedGrove().getState();
    }

    @Test
    void provision_dockerGatewayAliasNotAdded_blightsTheGrove(CapturedOutput output) {
        assertThat(plantThroughDevcontainerCli(ContainerRuntime.DOCKER, true, "{\"image\": \"ubuntu\"}", null))
            .isEqualTo(GroveState.BLIGHTED);
        assertThat(output.getAll()).contains("host.docker.internal:host-gateway");
        verifyNoInteractions(acornService);
    }

    @Test
    void provision_podmanNeedsNoGatewayAlias_isNotBlighted() {
        assertThat(plantThroughDevcontainerCli(ContainerRuntime.PODMAN, true, "{\"image\": \"ubuntu\"}", null))
            .isEqualTo(GroveState.FLOURISHING);
    }

    @Test
    void provision_acornDisabled_isNotBlighted() {
        assertThat(plantThroughDevcontainerCli(ContainerRuntime.DOCKER, false, "{\"image\": \"ubuntu\"}", null))
            .isEqualTo(GroveState.FLOURISHING);
    }

    @Test
    void provision_joiningAContainersNetwork_leavesTheAliasOutWithoutBlighting() {
        assertThat(plantThroughDevcontainerCli(ContainerRuntime.DOCKER, true,
            "{\"image\": \"ubuntu\", \"runArgs\": [\"--network=container:db\"]}", "/tmp/orchard-x"))
            .isEqualTo(GroveState.FLOURISHING);
    }

    @Test
    void provision_containerPlot_skipsCloudInit() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(containerPlot(),
            "https://github.com/user/repo", "main", "/h/ws", runner);

        assertThat(commands).isNotEmpty().noneMatch(c -> c.contains("cloud-init"));
    }

    @Test
    void provision_containerPlot_persistsFruitRemoteUserOnPlot() throws Exception {
        when(ownerProvider.growFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withRemoteEnv("/workspaces/repo", "vscode").withState(FruitState.RIPE)));
        provisionRecordingKeepingGrow(containerPlot(), mock(CommandRunner.class));

        ArgumentCaptor<GroveEntity> saved = ArgumentCaptor.forClass(GroveEntity.class);
        verify(groveRepository, atLeastOnce()).save(saved.capture());
        GroveEntity last = saved.getAllValues().getLast();
        assertThat(last.getState()).isEqualTo(GroveState.FLOURISHING);
        assertThat(((ContainerPlot) last.plot()).remoteUser()).isEqualTo("vscode");
    }

    @Test
    void provision_containerPlot_fruitWithoutRemoteUser_leavesPlotUnset() throws Exception {
        when(ownerProvider.growFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.RIPE)));
        provisionRecordingKeepingGrow(containerPlot(), mock(CommandRunner.class));

        ArgumentCaptor<GroveEntity> saved = ArgumentCaptor.forClass(GroveEntity.class);
        verify(groveRepository, atLeastOnce()).save(saved.capture());
        assertThat(((ContainerPlot) saved.getAllValues().getLast().plot()).remoteUser()).isNull();
    }

    private void provisionRecordingKeepingGrow(Plot plot, CommandRunner runner) throws Exception {
        when(runner.execute(any())).thenAnswer(inv -> {
            String command = inv.getArgument(0);
            if (command.contains("rev-parse")) return "abc123";
            if (command.startsWith("test -f")) return "yes";
            return "";
        });
        lenient().when(runner.execute(anyString(), anyLong())).thenReturn("");
        when(ownerProvider.host(any())).thenReturn(runner);
        when(ownerProvider.workspacePath(any())).thenReturn("/h/ws");
        when(ownerProvider.plantSubstrate(any())).thenAnswer(inv ->
            CompletableFuture.completedFuture(((Plot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        Grove grove = Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main").withPlot(plot);

        groveService.provisionGrove(grove, SeedSpec.AUTO);
    }

    @Test
    void provision_vmPlot_waitsForCloudInit() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(vmPlot(),
            "https://github.com/user/repo", "main", "/workspace", runner);

        assertThat(commands.get(0)).contains("cloud-init status");
    }

    @Test
    void clone_usesHostAndWorkspacePath() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(containerPlot(),
            "https://github.com/user/repo", "main", "/h/ws", runner);

        assertThat(commands).contains(
            LOCKED_GIT + " clone --branch 'main' --depth 1 -- 'https://github.com/user/repo' '/h/ws'",
            LOCKED_GIT + " -C '/h/ws' rev-parse HEAD");
        verify(ownerProvider, never()).vine(any());
    }

    private static final String LOCKED_GIT = "env GIT_TERMINAL_PROMPT=0 GIT_CONFIG_GLOBAL=/dev/null "
        + "GIT_CONFIG_NOSYSTEM=1 git -c core.hooksPath=/dev/null -c credential.helper=";

    private static final List<String> LOCKDOWN_FLAGS = List.of("GIT_TERMINAL_PROMPT=0",
        "GIT_CONFIG_GLOBAL=/dev/null", "GIT_CONFIG_NOSYSTEM=1", "core.hooksPath=/dev/null",
        "credential.helper=");

    @Test
    void clone_containerPlot_runsWithSanitizedGitEnvironment() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(containerPlot(),
            "https://github.com/user/repo", "main", "/h/ws", runner);

        String clone = commands.stream().filter(c -> c.contains(" clone ")).findFirst().orElseThrow();
        String revParse = commands.stream().filter(c -> c.contains("rev-parse")).findFirst().orElseThrow();
        assertThat(clone).contains(LOCKDOWN_FLAGS);
        assertThat(revParse).contains(LOCKDOWN_FLAGS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"git@github.com:o/r.git", "/srv/repo"})
    void clone_vmPlot_unchanged(String url) throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(vmPlot(), url, "main", "/workspace", runner);

        assertThat(commands).contains("git clone --branch 'main' --depth 1 -- '" + url + "' '/workspace'");
        assertThat(String.join("\n", commands)).doesNotContain("GIT_CONFIG_GLOBAL");
    }

    @Test
    void clone_vmPlot_localPathStillAllowed() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(vmPlot(), "/srv/repo", "main", "/workspace", runner);

        assertThat(commands).contains("git clone --branch 'main' --depth 1 -- '/srv/repo' '/workspace'");
    }

    @Test
    void cloneRepository_quotesBranchAndUrl() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(containerPlot(), HOSTILE_URL, HOSTILE_BRANCH,
            "/h/ws", runner);

        String clone = commands.stream().filter(c -> c.contains(" clone ")).findFirst().orElseThrow();
        assertThat(clone).contains("'" + HOSTILE_BRANCH + "'").contains("'" + HOSTILE_URL + "'");
        assertThat(clone.replace("'" + HOSTILE_BRANCH + "'", "").replace("'" + HOSTILE_URL + "'", ""))
            .doesNotContain(";").doesNotContain("$(");
    }

    private void storeToken(UUID cultivatorId, String token) {
        when(secretService.resolve(eq(cultivatorId), anyCollection()))
            .thenReturn(java.util.Map.of("GITHUB_TOKEN", token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private GroveEntity lastSavedGrove() {
        ArgumentCaptor<GroveEntity> saved = ArgumentCaptor.forClass(GroveEntity.class);
        verify(groveRepository, atLeastOnce()).save(saved.capture());
        return saved.getAllValues().getLast();
    }

    @Test
    void privateGithubCloneUsesStdinToken() throws Exception {
        UUID cultivator = UUID.randomUUID();
        storeToken(cultivator, "ghp_secret");
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(containerPlot(), "https://github.com/o/r.git", "main",
            "/h/ws", runner, "yes", cultivator);

        verify(runner).execute(anyString(), eq("ghp_secret\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)), anyLong());
        assertThat(String.join("\n", commands)).doesNotContain("ghp_secret");
    }

    @Test
    void tokenNotSentToOtherHost() throws Exception {
        UUID cultivator = UUID.randomUUID();
        lenient().when(secretService.resolve(eq(cultivator), anyCollection()))
            .thenReturn(java.util.Map.of("GITHUB_TOKEN", "ghp_secret".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        CommandRunner runner = mock(CommandRunner.class);
        provisionRecording(containerPlot(), "https://gitlab.com/o/r.git", "main", "/h/ws", runner, "yes", cultivator);

        verify(runner).execute(argThat(c -> c.contains(" clone ")), anyLong());
        verify(runner, never()).execute(anyString(), any(byte[].class), anyLong());
    }

    @Test
    void noStoredTokenRunsPublicClone() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(containerPlot(), "https://github.com/o/r.git", "main",
            "/h/ws", runner);

        verify(runner, never()).execute(anyString(), any(byte[].class), anyLong());
        assertThat(commands).contains(
            LOCKED_GIT + " clone --branch 'main' --depth 1 -- 'https://github.com/o/r.git' '/h/ws'");
    }

    private void provisionFailingClone(String message) throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(argThat(c -> c != null && c.contains(" clone ")), anyLong()))
            .thenThrow(new java.io.IOException(message));
        provisionUpToClone(runner, UUID.randomUUID());
    }

    private void provisionUpToClone(CommandRunner runner, UUID cultivatorId) throws Exception {
        lenient().when(ownerProvider.host(any())).thenReturn(runner);
        lenient().when(ownerProvider.workspacePath(any())).thenReturn("/h/ws");
        when(ownerProvider.plantSubstrate(any())).thenAnswer(inv ->
            CompletableFuture.completedFuture(((Plot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        Grove grove = Grove.plant(cultivatorId, "test", "https://github.com/o/r.git", "main")
            .withPlot(containerPlot());
        groveService.provisionGrove(grove, SeedSpec.AUTO);
    }

    @Test
    void aFailedCloneAbandonsThePlant() throws Exception {
        provisionFailingClone("fatal: Authentication failed for 'https://github.com/o/r.git/'");

        verify(ownerProvider).abandonPlant(any());
    }

    @Test
    void aFailedSeedDiscoveryAbandonsThePlant() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(any())).thenReturn("abc123");
        when(runner.readFile(anyString())).thenThrow(new IllegalStateException("cannot read"));

        provisionUpToClone(runner, UUID.randomUUID());

        verify(ownerProvider).abandonPlant(any());
        verify(ownerProvider, never()).growFruit(any(), any());
    }

    @Test
    void aBlightedSubstrateAbandonsThePlant() {
        Grove grove = Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main")
            .withPlot(containerPlot());
        when(ownerProvider.plantSubstrate(any())).thenReturn(
            CompletableFuture.completedFuture(grove.plot().withState(PlotState.BLIGHTED)));

        groveService.provisionGrove(grove, SeedSpec.AUTO);

        verify(ownerProvider).abandonPlant(any());
    }

    @Test
    void authFailureStopsProvisioning() throws Exception {
        provisionFailingClone("fatal: Authentication failed for 'https://github.com/o/r.git/'");

        GroveEntity last = lastSavedGrove();
        assertThat(last.getState()).isEqualTo(GroveState.BLIGHTED);
        assertThat(last.getFailureReason()).isEqualTo("GROVE_CLONE_AUTH_FAILED");
        verify(ownerProvider, never()).growFruit(any(), any());
    }

    @Test
    void otherCloneFailureStopsProvisioning() throws Exception {
        provisionFailingClone("Could not resolve host");

        GroveEntity last = lastSavedGrove();
        assertThat(last.getState()).isEqualTo(GroveState.BLIGHTED);
        assertThat(last.getFailureReason()).isEqualTo("GROVE_CLONE_FAILED");
        verify(ownerProvider, never()).growFruit(any(), any());
    }

    @Test
    void plantRejectsUrlWithPassword() {
        var request = new CreateGroveRequest("https://user:pw@github.com/o/r.git", "main", null, null, null);

        assertThatThrownBy(() -> groveService.plantGrove(UUID.randomUUID(), request))
            .isInstanceOf(IllegalArgumentException.class);
        verify(groveRepository, never()).save(any());
    }

    @Test
    void plantAcceptsUsernameOnlyUrl() throws Exception {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            var request = new CreateGroveRequest("ssh://git@github.com/o/r.git", "main", null, null, null);
            Grove result = groveService.plantGrove(UUID.randomUUID(), request);
            assertThat(result.repositoryUrl()).isEqualTo("ssh://git@github.com/o/r.git");
        }
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(containerPlot(), "ssh://git@github.com/o/r.git", "main",
            "/h/ws", runner);
        verify(runner, never()).execute(anyString(), any(byte[].class), anyLong());
        assertThat(commands).anyMatch(c -> c.startsWith(LOCKED_GIT + " clone "));
    }

    @Test
    void tokenWithEmbeddedNewlineMarksGroveWithReason() throws Exception {
        UUID cultivator = UUID.randomUUID();
        storeToken(cultivator, "ghp_a\nghp_b");
        provisionUpToClone(mock(CommandRunner.class), cultivator);

        GroveEntity last = lastSavedGrove();
        assertThat(last.getState()).isEqualTo(GroveState.BLIGHTED);
        assertThat(last.getFailureReason()).isEqualTo("GROVE_CLONE_TOKEN_INVALID");
        verify(ownerProvider, never()).growFruit(any(), any());
    }

    @Test
    void discoverSeed_readsRelativeToWorkspace() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        provisionRecording(containerPlot(), "https://github.com/user/repo", "main", "/h/ws", runner);

        verify(runner).readFile("/h/ws/.devcontainer/devcontainer.json");
        verify(runner, never()).readFile(startsWith("/workspace"));
    }

    @Test
    void ensureDevcontainerConfig_writesUnderWorkspace() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        List<String> commands = provisionRecording(containerPlot(),
            "https://github.com/user/repo", "main", "/h/ws", runner, "no");

        assertThat(commands).anyMatch(c -> c.startsWith("mkdir -p '/h/ws/.devcontainer'")
            && c.contains("> '/h/ws/.devcontainer/devcontainer.json'"));
    }

    /** A config written beside the repository's .devcontainer.json would be preferred to it. */
    @ParameterizedTest
    @ValueSource(strings = {".devcontainer/devcontainer.json", ".devcontainer.json"})
    void ensureDevcontainerConfig_leavesARepositoryThatHasAConfig(String config, @TempDir Path workspace)
            throws Exception {
        List<String> commands = provisionRecording(containerPlot(), "https://github.com/user/repo", "main",
            workspace.toString(), mock(CommandRunner.class), "no");
        String check = commands.stream().filter(c -> c.startsWith("test -f")).findFirst().orElseThrow();
        CommandRunner shell = new LocalCommandRunner();

        assertThat(shell.execute(check).trim()).isEqualTo("no");
        Files.createDirectories(workspace.resolve(config).getParent());
        Files.writeString(workspace.resolve(config), "{}");
        assertThat(shell.execute(check).trim()).isEqualTo("yes");
    }

    @Test
    void provisionGrove_attachesRegisteredKeysToPlotBeforePlanting() {
        UUID cultivatorId = UUID.randomUUID();
        Grove grove = Grove.plant(cultivatorId, "test", "https://github.com/user/repo", "main")
            .withPlot(VmPlot.germinate(UUID.randomUUID(), P_ID, SeedlingSpec.from(VmSpec.small())));

        SshPublicKey registered = SshPublicKey.register(cultivatorId, "laptop",
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAINu3uCEBEcYqqjErEWRewbGZw8qrfWt/0inp+HfZR7MR test@orchard.dev");
        when(sshPublicKeyService.listForCultivator(cultivatorId)).thenReturn(List.of(registered));

        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(P_ID)).thenReturn(provider);
        ArgumentCaptor<Plot> plotCaptor = ArgumentCaptor.forClass(Plot.class);
        when(provider.plantSubstrate(plotCaptor.capture()))
            .thenReturn(CompletableFuture.completedFuture(
                grove.plot().withState(PlotState.BLIGHTED)));

        groveService.provisionGrove(grove, SeedSpec.AUTO);

        assertThat(((VmPlot) plotCaptor.getValue()).authorizedKeys())
            .containsExactly(registered.publicKey());
    }

    @Test
    void provisionGrove_withNoRegisteredKeys_plantsPlotWithoutKeys() {
        UUID cultivatorId = UUID.randomUUID();
        Grove grove = Grove.plant(cultivatorId, "test", "https://github.com/user/repo", "main")
            .withPlot(VmPlot.germinate(UUID.randomUUID(), P_ID, SeedlingSpec.from(VmSpec.small())));

        when(sshPublicKeyService.listForCultivator(cultivatorId)).thenReturn(List.of());

        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(P_ID)).thenReturn(provider);
        ArgumentCaptor<Plot> plotCaptor = ArgumentCaptor.forClass(Plot.class);
        when(provider.plantSubstrate(plotCaptor.capture()))
            .thenReturn(CompletableFuture.completedFuture(
                grove.plot().withState(PlotState.BLIGHTED)));

        groveService.provisionGrove(grove, SeedSpec.AUTO);

        assertThat(((VmPlot) plotCaptor.getValue()).authorizedKeys()).isEmpty();
    }

    private static CreateGroveRequest plantOn(String provider) {
        return new CreateGroveRequest("https://github.com/user/my-repo", "main", null, null, null, null, provider);
    }

    @Test
    void plant_reservesOnTheProviderOfTheResolvedInstance() {
        GroveProvider other = mock(GroveProvider.class);
        ProviderInstance instance = new ProviderInstance(P_ID, "other", ProviderType.CONTAINER,
            java.util.Map.of(), false, 1, Instant.EPOCH, Instant.EPOCH);
        when(providerInstanceService.resolveForPlant("other")).thenReturn(instance);
        when(registry.provider(P_ID)).thenReturn(other);
        when(other.sizes()).thenReturn(PlotSizes.DEFAULT);
        when(other.reserve(any(), any())).thenAnswer(inv ->
            VmPlot.germinate(inv.getArgument(0), P_ID, inv.getArgument(1)));
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            Grove result = groveService.plantGrove(UUID.randomUUID(), plantOn("other"));

            assertThat(result.plot().providerId()).isEqualTo(P_ID);
            verify(other).reserve(any(), any());
            verify(defaultProvider, never()).reserve(any(), any());
        }
    }

    @Test
    void plant_whenResolutionFails_reservesAndSavesNothing() {
        when(providerInstanceService.resolveForPlant("nope"))
            .thenThrow(new NoSuchElementException("provider instance 'nope' not found"));
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> groveService.plantGrove(UUID.randomUUID(), plantOn("nope")))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessage("provider instance 'nope' not found");
            verify(defaultProvider, never()).reserve(any(), any());
            verify(groveRepository, never()).save(any());
        }
    }

    @Test
    void provisionGrove_onAClosedProvider_marksBlighted() {
        Grove grove = Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main")
            .withPlot(vmPlot());
        when(sshPublicKeyService.listForCultivator(any())).thenReturn(List.of());
        when(ownerProvider.plantSubstrate(any())).thenThrow(new RejectedExecutionException("closed"));

        groveService.provisionGrove(grove, SeedSpec.AUTO);

        ArgumentCaptor<GroveEntity> saved = ArgumentCaptor.forClass(GroveEntity.class);
        verify(groveRepository, atLeastOnce()).save(saved.capture());
        assertThat(saved.getAllValues().getLast().getState()).isEqualTo(GroveState.BLIGHTED);
        verify(ownerProvider, never()).growFruit(any(), any());
    }

    private static final PlotSerializer PLOTS = new PlotSerializer();
    private static final Seed SEED = Seed.devcontainer().name("test").image("ubuntu").build();

    private record Transition(GroveState expected, GroveState next, Plot plot) {}

    private final java.util.Map<UUID, GroveEntity> storedEntities = new java.util.concurrent.ConcurrentHashMap<>();

    private List<Transition> recordTransitions(int rows) {
        List<Transition> transitions = new java.util.concurrent.CopyOnWriteArrayList<>();
        lenient().when(groveRepository.transitionIfState(any(), any(), any(), any())).thenAnswer(inv -> {
            String plotJson = inv.getArgument(3);
            transitions.add(new Transition(inv.getArgument(1), inv.getArgument(2),
                plotJson == null ? null : PLOTS.deserialize(plotJson)));
            GroveEntity stored = storedEntities.get((UUID) inv.getArgument(0));
            if (rows == 1 && stored != null && stored.getState() == (GroveState) inv.getArgument(1)) {
                stored.setState((GroveState) inv.getArgument(2));
            }
            return rows;
        });
        return transitions;
    }

    private static VmPlot ownerPlot(PlotState state, String host) {
        return new VmPlot(UUID.randomUUID(), null, OWNER_ID, "vm-1", state,
            Instant.now(), null, host, 22, List.of(), VmSpec.small());
    }

    private Grove ownerGrove(GroveState state, PlotState plotState, FruitState fruitState) {
        Grove grove = Grove.plant(UUID.randomUUID(), "g", "https://example.invalid/r.git", "main")
            .withState(state)
            .withPlot(ownerPlot(plotState, "127.0.0.1"));
        return grove.withFruit(Fruit.bud(grove.id(), grove.plot().id(), SEED)
            .withContainerDetails("c1", List.of())
            .withState(fruitState));
    }

    /** Stubs the rows {@code entityToModel} reads, so the grove round-trips through the service. */
    private GroveEntity stubStored(Grove grove) {
        GroveEntity entity = GroveEntity.fromModel(grove);
        storedEntities.put(grove.id(), entity);
        when(groveRepository.findById(grove.id())).thenReturn(Optional.of(entity));
        lenient().when(fruitRepository.findByGroveId(grove.id()))
            .thenReturn(grove.fruits().stream().map(FruitEntity::fromModel).toList());
        return entity;
    }

    private static Grove storedAs(Grove grove, Transition last) {
        return grove.withState(last.next()).withPlot(last.plot());
    }

    @SuppressWarnings("unchecked")
    private List<Fruit> lastSavedFruits() {
        ArgumentCaptor<List<FruitEntity>> saved = ArgumentCaptor.forClass(List.class);
        verify(fruitRepository, atLeastOnce()).saveAll(saved.capture());
        return saved.getValue().stream().map(FruitEntity::toModel).toList();
    }

    private static Grove onGoneInstance(GroveState state, PlotState plotState) {
        Grove grove = Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main")
            .withState(state)
            .withPlot(new VmPlot(UUID.randomUUID(), null, GONE_ID, null, plotState,
                null, null, "127.0.0.1", 22, List.of(), VmSpec.small()));
        return grove.withFruit(Fruit.bud(grove.id(), grove.plot().id(), SEED).withContainerDetails("c1", List.of()));
    }

    @Test
    void completeStart_unregisteredOwner_blightsKeepingTheDormantPlot() {
        Grove accepted = onGoneInstance(GroveState.PLANTING, PlotState.DORMANT);
        List<Transition> transitions = recordTransitions(1);
        when(registry.provider(GONE_ID))
            .thenThrow(new IllegalStateException("Provider instance '" + GONE_ID + "' is not registered"));

        groveService.completeStart(accepted);

        Transition last = transitions.getLast();
        assertThat(last.next()).isEqualTo(GroveState.BLIGHTED);
        assertThat(last.plot().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void completeStop_resolvesTheProviderWhenItRuns() {
        Grove grove = ownerGrove(GroveState.FLOURISHING, PlotState.ROOTED, FruitState.RIPE);
        stubStored(grove);
        recordTransitions(1);
        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.stopGrove(grove.id()).orElseThrow();
        }
        GroveProvider rebuilt = mock(GroveProvider.class);
        when(registry.provider(OWNER_ID)).thenReturn(rebuilt);
        when(rebuilt.inspect(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));

        groveService.completeStop(accepted);

        verify(rebuilt).inspect(any());
        verifyNoInteractions(ownerProvider);
    }

    @Test
    void completeStop_keepsOneProviderAcrossItsPhases() {
        Grove grove = ownerGrove(GroveState.FLOURISHING, PlotState.ROOTED, FruitState.RIPE);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        GroveProvider rebuilt = mock(GroveProvider.class);
        AtomicReference<GroveProvider> current = new AtomicReference<>(ownerProvider);
        when(registry.provider(OWNER_ID)).thenAnswer(inv -> current.get());
        when(ownerProvider.inspect(any())).thenAnswer(inv -> {
            current.set(rebuilt);
            return CompletableFuture.completedFuture(inv.getArgument(0));
        });
        when(ownerProvider.pickFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.PICKED)));
        when(ownerProvider.dormant(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));
        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.stopGrove(grove.id()).orElseThrow();
        }

        groveService.completeStop(accepted);

        verify(ownerProvider).pickFruit(any(), any());
        verify(ownerProvider).dormant(any());
        verifyNoInteractions(rebuilt);
        assertThat(transitions.getLast().plot().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void completeStart_onAProviderWhoseExecutorIsClosed_marksBlighted() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.DORMANT, FruitState.PICKED);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.water(any())).thenThrow(new RejectedExecutionException("closed"));
        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.startGrove(grove.id()).orElseThrow();
        }

        groveService.completeStart(accepted);

        Transition last = transitions.getLast();
        assertThat(last.next()).isEqualTo(GroveState.BLIGHTED);
        assertThat(last.plot()).isEqualTo(accepted.plot());
        verify(ownerProvider, never()).ripenFruit(any(), any());
    }

    /** A WITHERED plot has no disk to power on: start is refused and nothing is re-planted. */
    @Test
    void startGrove_witheredPlot_refusedWithoutReserving() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.WITHERED, FruitState.PICKED);
        stubStored(grove);

        assertThatThrownBy(() -> groveService.startGrove(grove.id()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("WITHERED");
        verify(ownerProvider, never()).reserve(any(), any());
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
    }

    @Test
    void stopGrove_growingGrove_transitionsToDormant() {
        Grove grove = ownerGrove(GroveState.GROWING, PlotState.ROOTED, FruitState.RIPENING);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);

        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            Optional<Grove> result = groveService.stopGrove(grove.id());

            assertThat(result).isPresent();
            assertThat(result.get().state()).isEqualTo(GroveState.DORMANT);
            assertThat(transitions).extracting(Transition::expected, Transition::next).containsExactly(
                org.assertj.core.groups.Tuple.tuple(GroveState.GROWING, GroveState.DORMANT));
            assertThat(transitions.getFirst().plot()).isEqualTo(grove.plot());
        }
    }

    @Test
    void stopGrove_flourishingGrove_transitionsToDormant() {
        Grove grove = ownerGrove(GroveState.FLOURISHING, PlotState.ROOTED, FruitState.RIPE);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);

        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            Optional<Grove> result = groveService.stopGrove(grove.id());

            assertThat(result).isPresent();
            assertThat(result.get().state()).isEqualTo(GroveState.DORMANT);
            assertThat(transitions).extracting(Transition::expected, Transition::next).containsExactly(
                org.assertj.core.groups.Tuple.tuple(GroveState.FLOURISHING, GroveState.DORMANT));
            assertThat(transitions.getFirst().plot()).isEqualTo(grove.plot());
        }
    }

    @Test
    void stopGrove_plantingGrove_throws409() {
        Grove grove = withGerminatingPlot(Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main"))
            .withState(GroveState.PLANTING);
        stubStored(grove);

        assertThatThrownBy(() -> groveService.stopGrove(grove.id()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("PLANTING")
            .hasMessageContaining("GERMINATING");
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
    }

    @Test
    void stopGrove_nonexistentGrove_returnsEmpty() {
        when(groveRepository.findById(any())).thenReturn(Optional.empty());

        assertThat(groveService.stopGrove(UUID.randomUUID())).isEmpty();
    }

    @Test
    void stopGrove_neverUproots_keepsFruitRows_persistsDormantPlot() {
        Grove grove = ownerGrove(GroveState.FLOURISHING, PlotState.ROOTED, FruitState.RIPE);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.pickFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.PICKED)));
        when(ownerProvider.dormant(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));

        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.stopGrove(grove.id()).orElseThrow();
        }
        groveService.completeStop(accepted);

        InOrder order = inOrder(ownerProvider);
        order.verify(ownerProvider).pickFruit(any(), any());
        order.verify(ownerProvider).dormant(any());
        verify(ownerProvider, never()).uproot(any());
        verify(ownerProvider, never()).compostFruit(any(), any());
        verify(fruitRepository, never()).deleteAllById(any());
        verify(fruitRepository, never()).deleteAll(any());
        Transition last = transitions.getLast();
        assertThat(last.expected()).isEqualTo(GroveState.DORMANT);
        assertThat(last.next()).isEqualTo(GroveState.DORMANT);
        assertThat(last.plot().state()).isEqualTo(PlotState.DORMANT);
        assertThat(last.plot().id()).isEqualTo(grove.plot().id());
        assertThat(lastSavedFruits()).singleElement().satisfies(fruit -> {
            assertThat(fruit.id()).isEqualTo(grove.primaryFruit().id());
            assertThat(fruit.state()).isEqualTo(FruitState.PICKED);
        });
    }

    @Test
    void stopOfDormantInspectingPodStillReleasesIt() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.ROOTED, FruitState.RIPE);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.inspect(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));
        when(ownerProvider.dormantMayHoldCompute()).thenReturn(true);
        when(ownerProvider.dormant(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));

        groveService.completeStop(grove);

        verify(ownerProvider).dormant(any());
        assertThat(transitions.getLast().plot().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void stopOfDormantInspectingPodThatCannotBeReleasedIsBlightedRooted() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.ROOTED, FruitState.RIPE);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.inspect(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));
        when(ownerProvider.dormantMayHoldCompute()).thenReturn(true);
        when(ownerProvider.dormant(any()))
            .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("still there")));

        groveService.completeStop(grove);

        assertThat(transitions.getLast().next()).isEqualTo(GroveState.BLIGHTED);
        assertThat(transitions.getLast().plot().state()).isEqualTo(PlotState.ROOTED);
    }

    @Test
    void stopOfDormantVmDoesNotCallDormant() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.ROOTED, FruitState.RIPE);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.inspect(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));

        groveService.completeStop(grove);

        verify(ownerProvider, never()).dormant(any());
        assertThat(transitions.getLast().plot().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void stopOfBlightedDormantPodReleasesIt() {
        Grove grove = ownerGrove(GroveState.BLIGHTED, PlotState.DORMANT, FruitState.RIPE);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.dormantMayHoldCompute()).thenReturn(true);
        when(ownerProvider.inspect(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));
        when(ownerProvider.dormant(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));

        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.stopGrove(grove.id()).orElseThrow();
        }
        // Start needs a DORMANT plot, so it stays refused while the pod is being released.
        assertThat(transitions.getFirst().plot().state()).isEqualTo(PlotState.ROOTED);
        groveService.completeStop(accepted);

        verify(ownerProvider).dormant(any());
        assertThat(transitions.getLast().next()).isEqualTo(GroveState.DORMANT);
        assertThat(transitions.getLast().plot().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void stopOfBlightedDormantVmIsRefused() {
        Grove grove = ownerGrove(GroveState.BLIGHTED, PlotState.DORMANT, FruitState.RIPE);
        stubStored(grove);

        assertThatThrownBy(() -> groveService.stopGrove(grove.id()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("BLIGHTED")
            .hasMessageContaining("DORMANT");
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
        verify(ownerProvider, never()).dormant(any());
    }

    @Test
    void stopGrove_hibernatesBees() {
        Grove grove = ownerGrove(GroveState.FLOURISHING, PlotState.ROOTED, FruitState.RIPE);
        stubStored(grove);
        recordTransitions(1);

        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            groveService.stopGrove(grove.id());

            InOrder order = inOrder(groveRepository, beeService);
            order.verify(groveRepository).transitionIfState(
                grove.id(), GroveState.FLOURISHING, GroveState.DORMANT, GroveEntity.serializePlot(grove.plot()));
            order.verify(beeService).hibernateAll(grove.id());
            tsm.verify(() -> TransactionSynchronizationManager.registerSynchronization(any()));
            verifyNoInteractions(ownerProvider);
        }
    }

    @Test
    void stopGrove_fromBlightedWithRootedPlot_accepted() {
        Grove grove = ownerGrove(GroveState.BLIGHTED, PlotState.ROOTED, FruitState.RIPE);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);

        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            assertThat(groveService.stopGrove(grove.id())).get()
                .extracting(Grove::state).isEqualTo(GroveState.DORMANT);
            assertThat(transitions).extracting(Transition::expected, Transition::next).containsExactly(
                org.assertj.core.groups.Tuple.tuple(GroveState.BLIGHTED, GroveState.DORMANT));
        }
    }

    @Test
    void stopGrove_fromBlightedWithDormantPlot_throws409() {
        Grove grove = ownerGrove(GroveState.BLIGHTED, PlotState.DORMANT, FruitState.PICKED);
        stubStored(grove);

        assertThatThrownBy(() -> groveService.stopGrove(grove.id()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("BLIGHTED")
            .hasMessageContaining("DORMANT");
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
        verifyNoInteractions(beeService);
    }

    @Test
    void stopGrove_fromCleared_throws409() {
        Grove grove = ownerGrove(GroveState.CLEARED, PlotState.WITHERED, FruitState.PICKED);
        stubStored(grove);

        assertThatThrownBy(() -> groveService.stopGrove(grove.id()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("CLEARED");
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
        verifyNoInteractions(beeService);
    }

    @Test
    void stopGrove_dormantFails_blightsWithRootedPlot() {
        Grove grove = ownerGrove(GroveState.FLOURISHING, PlotState.ROOTED, FruitState.RIPE);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.pickFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.PICKED)));
        when(ownerProvider.dormant(any())).thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("poweroff timed out")));

        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.stopGrove(grove.id()).orElseThrow();
        }
        groveService.completeStop(accepted);

        Transition last = transitions.getLast();
        assertThat(last.expected()).isEqualTo(GroveState.DORMANT);
        assertThat(last.next()).isEqualTo(GroveState.BLIGHTED);
        assertThat(last.plot().state()).isEqualTo(PlotState.ROOTED);
        verify(ownerProvider, never()).uproot(any());

        stubStored(storedAs(accepted, last));
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            assertThat(groveService.stopGrove(grove.id())).get()
                .extracting(Grove::state).isEqualTo(GroveState.DORMANT);
        }
    }

    @Test
    void stopGrove_plotAlreadyDormant_skipsPickAndDormant_endsDormant() {
        Grove grove = ownerGrove(GroveState.BLIGHTED, PlotState.ROOTED, FruitState.RIPE);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.inspect(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));
        lenient().when(ownerProvider.pickFruit(any(), any())).thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("ssh: connection refused")));

        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.stopGrove(grove.id()).orElseThrow();
        }
        groveService.completeStop(accepted);

        verify(ownerProvider, never()).pickFruit(any(), any());
        verify(ownerProvider, never()).dormant(any());
        Transition last = transitions.getLast();
        assertThat(last.expected()).isEqualTo(GroveState.DORMANT);
        assertThat(last.next()).isEqualTo(GroveState.DORMANT);
        assertThat(last.plot().state()).isEqualTo(PlotState.DORMANT);
        assertThat(last.plot().id()).isEqualTo(grove.plot().id());
    }

    @Test
    void stopGrove_lostRace_transitionReturnsZero_throws409() {
        Grove grove = ownerGrove(GroveState.FLOURISHING, PlotState.ROOTED, FruitState.RIPE);
        stubStored(grove);
        recordTransitions(0);

        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> groveService.stopGrove(grove.id()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stop");
            tsm.verify(() -> TransactionSynchronizationManager.registerSynchronization(any()), never());
        }
        verifyNoInteractions(beeService, ownerProvider, eventPublisher);
    }

    @Test
    void startGrove_lostRace_transitionReturnsZero_throws409_noWater() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.DORMANT, FruitState.PICKED);
        stubStored(grove);
        recordTransitions(0);

        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            assertThatThrownBy(() -> groveService.startGrove(grove.id()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("start");
            tsm.verify(() -> TransactionSynchronizationManager.registerSynchronization(any()), never());
        }
        verify(ownerProvider, never()).water(any());
        verifyNoInteractions(ownerProvider, eventPublisher);
    }

    @Test
    void startGrove_dormantGrove_transitionsToPlantingKeepingPlot() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.DORMANT, FruitState.PICKED);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);

        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            Optional<Grove> result = groveService.startGrove(grove.id());

            assertThat(result).isPresent();
            assertThat(result.get().state()).isEqualTo(GroveState.PLANTING);
            assertThat(result.get().plot().id()).isEqualTo(grove.plot().id());
            assertThat(result.get().plot().state()).isEqualTo(PlotState.DORMANT);
            assertThat(transitions).extracting(Transition::expected, Transition::next).containsExactly(
                org.assertj.core.groups.Tuple.tuple(GroveState.DORMANT, GroveState.PLANTING));
            verify(ownerProvider, never()).reserve(any(), any());
        }
    }

    @Test
    void startGrove_growingGrove_throws409() {
        Grove grove = ownerGrove(GroveState.GROWING, PlotState.ROOTED, FruitState.RIPENING);
        stubStored(grove);

        assertThatThrownBy(() -> groveService.startGrove(grove.id()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("GROWING");
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
    }

    @Test
    void startGrove_nonexistentGrove_returnsEmpty() {
        when(groveRepository.findById(any())).thenReturn(Optional.empty());

        assertThat(groveService.startGrove(UUID.randomUUID())).isEmpty();
    }

    @Test
    void startGrove_neverPlants_watersThenRipens() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.DORMANT, FruitState.PICKED);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.water(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((VmPlot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        when(ownerProvider.ripenFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.RIPE)));

        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.startGrove(grove.id()).orElseThrow();
        }
        groveService.completeStart(accepted);

        verifyNoInteractions(beeService);
        InOrder order = inOrder(ownerProvider);
        order.verify(ownerProvider).water(any());
        order.verify(ownerProvider).ripenFruit(
            org.mockito.ArgumentMatchers.argThat(p -> p.state() == PlotState.ROOTED), any());
        verify(ownerProvider, never()).plantSubstrate(any());
        verify(ownerProvider, never()).reserve(any(), any());
        verify(ownerProvider, never()).growFruit(any(), any());
        verify(ownerProvider, never()).vine(any());
        verify(ownerProvider, never()).verifyDevcontainerCli(any(), any());
        assertThat(transitions).extracting(Transition::expected, Transition::next).containsExactly(
            org.assertj.core.groups.Tuple.tuple(GroveState.DORMANT, GroveState.PLANTING),
            org.assertj.core.groups.Tuple.tuple(GroveState.PLANTING, GroveState.GROWING),
            org.assertj.core.groups.Tuple.tuple(GroveState.GROWING, GroveState.GROWING),
            org.assertj.core.groups.Tuple.tuple(GroveState.GROWING, GroveState.FLOURISHING));
        assertThat(transitions.getLast().plot().state()).isEqualTo(PlotState.ROOTED);
        assertThat(lastSavedFruits()).singleElement()
            .extracting(Fruit::state).isEqualTo(FruitState.RIPE);
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(events.capture());
        assertThat(events.getAllValues()).map(e -> ((GroveStateChangedEvent) e).newState())
            .containsExactly(GroveState.PLANTING, GroveState.GROWING, GroveState.FLOURISHING);
    }

    @Test
    void startGrove_fromBlightedWithDormantPlot_walksPlantingGrowing() {
        Grove grove = ownerGrove(GroveState.BLIGHTED, PlotState.DORMANT, FruitState.PICKED);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.water(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((VmPlot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        when(ownerProvider.ripenFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.RIPE)));

        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.startGrove(grove.id()).orElseThrow();
        }
        groveService.completeStart(accepted);

        assertThat(transitions).extracting(Transition::expected, Transition::next).containsExactly(
            org.assertj.core.groups.Tuple.tuple(GroveState.BLIGHTED, GroveState.PLANTING),
            org.assertj.core.groups.Tuple.tuple(GroveState.PLANTING, GroveState.GROWING),
            org.assertj.core.groups.Tuple.tuple(GroveState.GROWING, GroveState.GROWING),
            org.assertj.core.groups.Tuple.tuple(GroveState.GROWING, GroveState.FLOURISHING));
        verify(ownerProvider, never()).plantSubstrate(any());
    }

    @ParameterizedTest
    @EnumSource(value = PlotState.class, names = "DORMANT", mode = EnumSource.Mode.EXCLUDE)
    void startGrove_refusedWhilePlotNotDormant(PlotState plotState) {
        Grove grove = ownerGrove(GroveState.DORMANT, plotState, FruitState.RIPE);
        stubStored(grove);

        assertThatThrownBy(() -> groveService.startGrove(grove.id()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("DORMANT")
            .hasMessageContaining(plotState.name());
        verify(groveRepository, never()).transitionIfState(any(), any(), any(), any());
        verifyNoInteractions(ownerProvider);
    }

    @Test
    void startGrove_ripenFailure_blightsWithRootedPlot_thenStopAccepted() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.DORMANT, FruitState.PICKED);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.water(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((VmPlot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        when(ownerProvider.ripenFruit(any(), any())).thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("container missing")));

        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.startGrove(grove.id()).orElseThrow();
        }
        groveService.completeStart(accepted);

        Transition last = transitions.getLast();
        assertThat(last.expected()).isEqualTo(GroveState.GROWING);
        assertThat(last.next()).isEqualTo(GroveState.BLIGHTED);
        assertThat(last.plot().state()).isEqualTo(PlotState.ROOTED);

        stubStored(storedAs(accepted, last));
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            assertThat(groveService.stopGrove(grove.id())).get()
                .extracting(Grove::state).isEqualTo(GroveState.DORMANT);
        }
    }

    @Test
    void startGrove_waterFailure_blightsWithDormantPlot_thenStartAccepted() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.DORMANT, FruitState.PICKED);
        stubStored(grove);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.water(any())).thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("boot timed out")));

        Grove accepted;
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            accepted = groveService.startGrove(grove.id()).orElseThrow();
        }
        groveService.completeStart(accepted);

        Transition last = transitions.getLast();
        assertThat(last.expected()).isEqualTo(GroveState.PLANTING);
        assertThat(last.next()).isEqualTo(GroveState.BLIGHTED);
        assertThat(last.plot().state()).isEqualTo(PlotState.DORMANT);
        verify(ownerProvider, never()).ripenFruit(any(), any());

        stubStored(storedAs(accepted, last));
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            assertThat(groveService.startGrove(grove.id())).get()
                .extracting(Grove::state).isEqualTo(GroveState.PLANTING);
        }
    }

    @Test
    void startGrove_noFruit_blightsWithRootedPlot() {
        Grove grove = ownerGrove(GroveState.PLANTING, PlotState.DORMANT, FruitState.PICKED).withFruits(List.of());
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.water(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((VmPlot) inv.getArgument(0)).withState(PlotState.ROOTED)));

        groveService.completeStart(grove);

        assertThat(transitions).extracting(Transition::next)
            .containsExactly(GroveState.GROWING, GroveState.BLIGHTED);
        Transition last = transitions.getLast();
        assertThat(last.expected()).isEqualTo(GroveState.GROWING);
        assertThat(last.plot().state()).isEqualTo(PlotState.ROOTED);
        verify(ownerProvider, never()).ripenFruit(any(), any());
    }

    @Test
    void startGrove_fruitWithoutContainer_blightsWithRootedPlot() {
        Grove withContainer = ownerGrove(GroveState.PLANTING, PlotState.DORMANT, FruitState.PICKED);
        Fruit containerless = Fruit.bud(withContainer.id(), withContainer.plot().id(), SEED);
        Grove grove = withContainer.withFruit(containerless);
        List<Transition> transitions = recordTransitions(1);
        when(ownerProvider.water(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((VmPlot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        lenient().when(ownerProvider.ripenFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.RIPE)));

        groveService.completeStart(grove);

        assertThat(transitions).extracting(Transition::next)
            .containsExactly(GroveState.GROWING, GroveState.BLIGHTED);
        Transition last = transitions.getLast();
        assertThat(last.expected()).isEqualTo(GroveState.GROWING);
        assertThat(last.plot().state()).isEqualTo(PlotState.ROOTED);
        verify(ownerProvider, never()).ripenFruit(any(),
            org.mockito.ArgumentMatchers.argThat(f -> f.id().equals(containerless.id())));
    }

    @Test
    void asyncStep_abandonsWhenAdvanceReturnsFalse() {
        Grove grove = ownerGrove(GroveState.PLANTING, PlotState.DORMANT, FruitState.PICKED);
        List<Transition> transitions = recordTransitions(0);
        when(ownerProvider.water(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((VmPlot) inv.getArgument(0)).withState(PlotState.ROOTED)));

        groveService.completeStart(grove);

        assertThat(transitions).singleElement().extracting(Transition::next).isEqualTo(GroveState.GROWING);
        verify(fruitRepository, never()).saveAll(any());
        verify(eventPublisher, never()).publishEvent(any());
        verify(ownerProvider).water(any());
        verifyNoMoreInteractions(ownerProvider);
    }

    @Test
    void provision_ripeFruit_injectsBeforeFlourishing() throws Exception {
        when(ownerProvider.growFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withRemoteEnv("/workspaces/repo", "vscode").withState(FruitState.RIPE)));
        provisionRecordingKeepingGrow(containerPlot(), mock(CommandRunner.class));

        InOrder order = inOrder(secretInjector, groveRepository);
        order.verify(secretInjector).inject(eq(ownerProvider),
            org.mockito.ArgumentMatchers.argThat(g -> g.plot() instanceof ContainerPlot c
                && "vscode".equals(c.remoteUser())),
            org.mockito.ArgumentMatchers.argThat(f -> f.state() == FruitState.RIPE));
        order.verify(groveRepository).save(
            org.mockito.ArgumentMatchers.argThat(e -> e.getState() == GroveState.FLOURISHING));
        verify(groveRepository, times(1)).save(
            org.mockito.ArgumentMatchers.argThat(e -> e.getState() == GroveState.FLOURISHING));
    }

    @Test
    void provision_injectorThrows_blights() throws Exception {
        when(ownerProvider.growFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withRemoteEnv("/workspaces/repo", "vscode").withState(FruitState.RIPE)));
        doThrow(new SecretDeliveryException("declared secrets cannot be delivered", null))
            .when(secretInjector).inject(any(), any(), any());
        provisionRecordingKeepingGrow(containerPlot(), mock(CommandRunner.class));

        ArgumentCaptor<GroveEntity> saved = ArgumentCaptor.forClass(GroveEntity.class);
        verify(groveRepository, atLeastOnce()).save(saved.capture());
        assertThat(saved.getAllValues().getLast().getState()).isEqualTo(GroveState.BLIGHTED);
        assertThat(saved.getAllValues()).noneMatch(e -> e.getState() == GroveState.FLOURISHING);
    }

    @Test
    void provision_rottedFruit_doesNotInject() throws Exception {
        when(ownerProvider.growFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.ROTTED)));
        provisionRecordingKeepingGrow(containerPlot(), mock(CommandRunner.class));

        verify(secretInjector, never()).inject(any(), any(), any());
    }

    private Grove startingGrove() {
        Grove grove = ownerGrove(GroveState.PLANTING, PlotState.DORMANT, FruitState.PICKED);
        GroveEntity entity = GroveEntity.fromModel(grove);
        storedEntities.put(grove.id(), entity);
        lenient().when(groveRepository.findById(grove.id())).thenReturn(Optional.of(entity));
        when(ownerProvider.water(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((VmPlot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        return grove;
    }

    private void ripenSucceeds() {
        when(ownerProvider.ripenFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.RIPE)));
    }

    @Test
    void completeStart_injectsAfterRipen() {
        Grove grove = startingGrove();
        List<Transition> transitions = recordTransitions(1);
        ripenSucceeds();

        groveService.completeStart(grove);

        InOrder order = inOrder(ownerProvider, secretInjector, groveRepository);
        order.verify(ownerProvider).ripenFruit(any(), any());
        order.verify(secretInjector).inject(eq(ownerProvider),
            org.mockito.ArgumentMatchers.argThat(g -> g.id().equals(grove.id())),
            org.mockito.ArgumentMatchers.argThat(f -> f.state() == FruitState.RIPE && "c1".equals(f.containerId())));
        order.verify(groveRepository).transitionIfState(
            eq(grove.id()), eq(GroveState.GROWING), eq(GroveState.FLOURISHING), any());
        assertThat(transitions).extracting(Transition::next)
            .containsExactly(GroveState.GROWING, GroveState.GROWING, GroveState.FLOURISHING);
    }

    @Test
    void completeStart_injectorThrows_blights() {
        Grove grove = startingGrove();
        List<Transition> transitions = recordTransitions(1);
        ripenSucceeds();
        doThrow(new SecretDeliveryException("declared secrets cannot be delivered", null))
            .when(secretInjector).inject(any(), any(), any());

        groveService.completeStart(grove);

        assertThat(transitions).extracting(Transition::next)
            .containsExactly(GroveState.GROWING, GroveState.GROWING, GroveState.BLIGHTED);
        assertThat(transitions.getLast().expected()).isEqualTo(GroveState.GROWING);
        assertThat(transitions.getLast().plot().state()).isEqualTo(PlotState.ROOTED);
    }

    @Test
    void completeStart_acornStartThrows_blights() {
        Grove grove = startingGrove();
        List<Transition> transitions = recordTransitions(1);
        ripenSucceeds();
        doThrow(new IllegalStateException("could not install acorn"))
            .when(acornService).start(any(), any(), any());

        groveService.completeStart(grove);

        assertThat(transitions).extracting(Transition::next)
            .containsExactly(GroveState.GROWING, GroveState.GROWING, GroveState.BLIGHTED);
    }

    @Test
    void completeStart_lostRace_doesNotInject() {
        Grove grove = startingGrove();
        recordTransitions(0);

        groveService.completeStart(grove);

        verify(secretInjector, never()).inject(any(), any(), any());
        verify(ownerProvider, never()).ripenFruit(any(), any());
    }

    @Test
    void completeStart_clearedAfterRipen_skipsInject() {
        Grove grove = startingGrove();
        List<Transition> transitions = recordTransitions(1);
        ripenSucceeds();
        doReturn(0).when(groveRepository)
            .transitionIfState(any(), eq(GroveState.GROWING), eq(GroveState.GROWING), any());

        groveService.completeStart(grove);

        verify(secretInjector, never()).inject(any(), any(), any());
        assertThat(transitions).extracting(Transition::next).containsExactly(GroveState.GROWING);
        verify(groveRepository, never()).transitionIfState(any(), any(), eq(GroveState.FLOURISHING), any());
    }

    @Test
    void asyncStop_abandonsWhenAdvanceReturnsFalse() {
        Grove grove = ownerGrove(GroveState.DORMANT, PlotState.ROOTED, FruitState.RIPE);
        List<Transition> transitions = recordTransitions(0);
        when(ownerProvider.pickFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.PICKED)));

        groveService.completeStop(grove);

        assertThat(transitions).singleElement().extracting(Transition::next).isEqualTo(GroveState.DORMANT);
        verify(fruitRepository, never()).saveAll(any());
        verify(eventPublisher, never()).publishEvent(any());
        verify(ownerProvider).inspect(any());
        verify(ownerProvider).pickFruit(any(), any());
        verifyNoMoreInteractions(ownerProvider);
    }

    /** Gates the afterCommit wiring, which the direct completeStop/completeStart calls bypass. */
    @Test
    void stopAndStart_dispatchAsyncWorkAfterCommit() {
        Grove running = ownerGrove(GroveState.FLOURISHING, PlotState.ROOTED, FruitState.RIPE);
        Grove stopped = ownerGrove(GroveState.DORMANT, PlotState.DORMANT, FruitState.PICKED);
        stubStored(running);
        stubStored(stopped);
        recordTransitions(1);
        when(ownerProvider.pickFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.PICKED)));
        when(ownerProvider.dormant(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.DORMANT)));
        when(ownerProvider.water(any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Plot) inv.getArgument(0)).withState(PlotState.ROOTED)));
        when(ownerProvider.ripenFruit(any(), any())).thenAnswer(inv -> CompletableFuture.completedFuture(
            ((Fruit) inv.getArgument(1)).withState(FruitState.RIPE)));

        try (MockedStatic<TransactionSynchronizationManager> tsm =
                mockStatic(TransactionSynchronizationManager.class)) {
            tsm.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
                .thenAnswer(invocation -> {
                    ((TransactionSynchronization) invocation.getArgument(0)).afterCommit();
                    return null;
                });

            groveService.stopGrove(running.id());
            groveService.startGrove(stopped.id());

            verify(ownerProvider, timeout(2000)).dormant(
                org.mockito.ArgumentMatchers.argThat(p -> p.id().equals(running.plot().id())));
            verify(ownerProvider, timeout(2000)).ripenFruit(
                org.mockito.ArgumentMatchers.argThat(p -> p.id().equals(stopped.plot().id())), any());
        }
    }

    @Test
    void clearGrove_clearingGrove_rejectedWithoutTeardown() {
        Grove grove = groveWithPlot();
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        when(groveRepository.findById(grove.id())).thenReturn(Optional.of(entity));

        groveService.clearGrove(grove.id());

        verify(groveRepository, never()).save(any());
        verifyNoInteractions(registry);
    }

    @Test
    void clearGrove_clearedGrove_isNoOp() {
        Grove grove = groveWithPlot();
        GroveEntity entity = entityFor(grove, GroveState.CLEARED);
        when(groveRepository.findById(grove.id())).thenReturn(Optional.of(entity));

        groveService.clearGrove(grove.id());

        verify(groveRepository, never()).save(any());
        verifyNoInteractions(registry);
    }

    @Test
    void clearGrove_orphanedGrove_acceptedAndProceeds() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class)) {
            Grove grove = groveWithPlot();
            GroveEntity entity = entityFor(grove, GroveState.ORPHANED);
            when(groveRepository.findById(grove.id())).thenReturn(Optional.of(entity));

            groveService.clearGrove(grove.id());

            ArgumentCaptor<GroveEntity> saved = ArgumentCaptor.forClass(GroveEntity.class);
            verify(groveRepository).save(saved.capture());
            assertThat(saved.getValue().getState()).isEqualTo(GroveState.CLEARING);
            tsm.verify(() -> TransactionSynchronizationManager.registerSynchronization(any()));
        }
    }

    /** A freshly germinated VM plot: not yet ROOTED and without a host. */
    private Grove groveWithPlot() {
        Grove grove = Grove.plant(
            UUID.randomUUID(), "g", "https://example.invalid/r.git", "main");
        return grove.withPlot(VmPlot.germinate(grove.id(), DEFAULT_ID,
            SeedlingSpec.from(new VmSpec(2, 4096, 20, "small", null))));
    }

    private static Grove withGerminatingPlot(Grove grove) {
        return grove.withPlot(VmPlot.germinate(grove.id(), DEFAULT_ID, SeedlingSpec.from(VmSpec.small())));
    }

    private GroveEntity entityFor(Grove grove, GroveState state) {
        return GroveEntity.fromModel(grove.withState(state));
    }

    @Test
    void tearDownAndRecord_onAClosedProvider_marksOrphaned() {
        Grove grove = groveWithPlot();
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(DEFAULT_ID)).thenReturn(provider);
        when(provider.uproot(any())).thenThrow(new RejectedExecutionException("closed"));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        assertThat(entity.getState()).isEqualTo(GroveState.ORPHANED);
        verify(fruitRepository, never()).deleteAllById(any());
    }

    @Test
    void tearDownAndRecord_marksOrphanedWhenUprootFails() {
        Grove grove = groveWithPlot();
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(DEFAULT_ID)).thenReturn(provider);
        when(provider.uproot(any())).thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("provider gone")));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        // Prove the failure came from uproot, not from something incidental upstream.
        verify(provider).uproot(any());
        ArgumentCaptor<GroveEntity> saved = ArgumentCaptor.forClass(GroveEntity.class);
        verify(groveRepository, atLeastOnce()).save(saved.capture());
        assertThat(saved.getValue().getState()).isEqualTo(GroveState.ORPHANED);
    }

    /**
     * Guards the original defect: CLEARED was set in a `finally`, so failure and success
     * produced the same terminal state. "not CLEARED" is the load-bearing half — "ORPHANED"
     * alone would still pass if some other non-terminal state were set.
     */
    @Test
    void tearDownAndRecord_neverMarksClearedOnFailure() {
        Grove grove = groveWithPlot();
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(DEFAULT_ID)).thenReturn(provider);
        when(provider.uproot(any())).thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("provider gone")));

        // The captor holds one mutable GroveEntity, so getAllValues() would return N aliases of
        // the same final-state object. Record the state AT SAVE TIME instead.
        List<GroveState> atSave = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(groveRepository.save(any())).thenAnswer(inv -> {
            atSave.add(((GroveEntity) inv.getArgument(0)).getState());
            return inv.getArgument(0);
        });

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        verify(provider).uproot(any());
        verify(groveRepository, atLeastOnce()).save(any());
        assertThat(atSave).doesNotContain(GroveState.CLEARED);
    }

    /**
     * Retaining the rows is the point: they name what leaked. The old ordering deleted them
     * before uproot, destroying the only record of the orphaned resource.
     */
    @Test
    void tearDownAndRecord_retainsFruitRowsWhenTeardownFails() {
        Grove grove = groveWithPlot();
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(DEFAULT_ID)).thenReturn(provider);
        when(provider.uproot(any())).thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("provider gone")));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        verify(provider).uproot(any());
        verify(fruitRepository, never()).deleteAllById(any());
    }

    @Test
    void tearDownAndRecord_marksClearedAndDeletesFruitWhenTeardownSucceeds() {
        Grove grove = groveWithPlot();
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(DEFAULT_ID)).thenReturn(provider);
        when(provider.uproot(any())).thenReturn(CompletableFuture.completedFuture(null));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        ArgumentCaptor<GroveEntity> saved = ArgumentCaptor.forClass(GroveEntity.class);
        verify(groveRepository, atLeastOnce()).save(saved.capture());
        assertThat(saved.getValue().getState()).isEqualTo(GroveState.CLEARED);
        verify(fruitRepository).deleteAllById(any());
        // Clearing the grove also revokes its acorn secret in fence.
        verify(acornService).revoke(grove.id());
    }

    /**
     * Guards the generation constraint: deleteAllById must receive the ids captured in
     * {@code grove.fruits()}, not a re-query result. findByGroveId is left unstubbed on purpose —
     * a regression to re-querying would yield an empty list and fail this assertion.
     */
    @Test
    void tearDownAndRecord_deletesOnlyCapturedFruitGeneration() {
        Seed seed = Seed.devcontainer().name("test").image("ubuntu").build();
        Grove grove = groveWithPlot();
        Fruit fruit = Fruit.bud(grove.id(), grove.plot().id(), seed);
        grove = grove.withFruit(fruit);
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(DEFAULT_ID)).thenReturn(provider);
        when(provider.uproot(any())).thenReturn(CompletableFuture.completedFuture(null));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<UUID>> deletedIds = ArgumentCaptor.forClass(List.class);
        verify(fruitRepository).deleteAllById(deletedIds.capture());
        assertThat(deletedIds.getValue()).containsExactly(fruit.id());
    }

    /**
     * Guards the Phase 1 / Phase 2 split: bookkeeping failing after the substrate was released
     * must not report ORPHANED, since nothing leaked. In-process only — if Phase 2's own
     * {@code save} fails, the row keeps CLEARING and the reconciler marks it ORPHANED later.
     */
    @Test
    void tearDownAndRecord_doesNotReportOrphanedWhenOnlyBookkeepingFails() {
        Grove grove = groveWithPlot();
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(DEFAULT_ID)).thenReturn(provider);
        when(provider.uproot(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(groveRepository.save(any())).thenThrow(new RuntimeException("db down"));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        verify(provider).uproot(any());
        assertThat(entity.getState()).isNotEqualTo(GroveState.ORPHANED);
    }

    /**
     * Ordering guard: teardown must precede record deletion, which is what makes a failed
     * teardown recoverable.
     */
    @Test
    void tearDownAndRecord_uprootsBeforeDeletingFruitRows() {
        Grove grove = groveWithPlot();
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        GroveProvider provider = mock(GroveProvider.class);
        when(registry.provider(DEFAULT_ID)).thenReturn(provider);
        when(provider.uproot(any())).thenReturn(CompletableFuture.completedFuture(null));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        InOrder order = inOrder(provider, fruitRepository);
        order.verify(provider).uproot(any());
        order.verify(fruitRepository).deleteAllById(any());
    }

    private Grove ownerGroveWithContainerFruits(String... containerIds) {
        Grove grove = Grove.plant(UUID.randomUUID(), "g", "https://example.invalid/r.git", "main");
        grove = grove.withPlot(VmPlot.germinate(grove.id(), OWNER_ID, SeedlingSpec.from(VmSpec.small())));
        Seed seed = Seed.devcontainer().name("test").image("ubuntu").build();
        for (String containerId : containerIds) {
            grove = grove.withFruit(Fruit.bud(grove.id(), grove.plot().id(), seed)
                .withContainerDetails(containerId, List.of()));
        }
        return grove;
    }

    private static Plot sapling(Plot plot) {
        return plot.withState(PlotState.ROOTED);
    }

    @Test
    void tearDown_compostFailure_stillUproots() {
        Grove grove = ownerGroveWithContainerFruits("c1", "c2");
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        List<GroveState> atSave = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(groveRepository.save(any())).thenAnswer(inv -> {
            atSave.add(((GroveEntity) inv.getArgument(0)).getState());
            return inv.getArgument(0);
        });
        when(ownerProvider.inspect(any())).thenReturn(
            CompletableFuture.completedFuture(sapling(grove.plot())));
        when(ownerProvider.compostFruit(any(), any())).thenAnswer(inv ->
            "c1".equals(((Fruit) inv.getArgument(1)).containerId())
                ? CompletableFuture.failedFuture(new IllegalStateException("sshd down"))
                : CompletableFuture.completedFuture(null));
        when(ownerProvider.uproot(any())).thenReturn(CompletableFuture.completedFuture(null));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        InOrder order = inOrder(ownerProvider);
        order.verify(ownerProvider).compostFruit(any(), org.mockito.ArgumentMatchers.argThat(f -> "c1".equals(f.containerId())));
        order.verify(ownerProvider).compostFruit(any(), org.mockito.ArgumentMatchers.argThat(f -> "c2".equals(f.containerId())));
        order.verify(ownerProvider).uproot(any());
        assertThat(atSave).contains(GroveState.CLEARED).doesNotContain(GroveState.ORPHANED);
    }

    @Test
    void tearDown_inspectThrows_skipsCompostAndUproots() {
        Grove grove = ownerGroveWithContainerFruits("c1");
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        when(ownerProvider.inspect(any())).thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("gone")));
        when(ownerProvider.uproot(any())).thenReturn(CompletableFuture.completedFuture(null));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        verify(ownerProvider, never()).compostFruit(any(), any());
        verify(ownerProvider).uproot(any());
        assertThat(entity.getState()).isEqualTo(GroveState.CLEARED);
    }

    @Test
    void tearDown_unregisteredOwner_marksOrphanedAndKeepsRow() {
        Grove grove = ownerGroveWithContainerFruits("c1");
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        when(registry.provider(OWNER_ID)).thenThrow(new IllegalStateException("no provider"));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        assertThat(entity.getState()).isEqualTo(GroveState.ORPHANED);
        verify(groveRepository).save(entity);
        verify(fruitRepository, never()).deleteAllById(any());
    }

    @Test
    void tearDown_success_persistsClearedWithWitheredPlotInOneSave() {
        Grove grove = ownerGroveWithContainerFruits();
        GroveEntity entity = entityFor(grove, GroveState.CLEARING);
        List<PlotState> plotStatesAtSave = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<GroveState> statesAtSave = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(groveRepository.save(any())).thenAnswer(inv -> {
            GroveEntity saved = inv.getArgument(0);
            statesAtSave.add(saved.getState());
            plotStatesAtSave.add(saved.plot().state());
            return saved;
        });
        when(ownerProvider.uproot(any())).thenReturn(CompletableFuture.completedFuture(null));

        groveService.tearDownAndRecord(grove.id(), grove, entity);

        assertThat(statesAtSave).containsExactly(GroveState.CLEARED);
        assertThat(plotStatesAtSave).containsExactly(PlotState.WITHERED);
        assertThat(entity.plot().id()).isEqualTo(grove.plot().id());
    }

    private static final String CLONE_TOKEN = "gh'p$tok\"en";

    @Test
    void tokenNeverAppearsInCloneCommand() {
        String cmd = GroveService.cloneCommand("git", "main", "https://github.com/o/r.git", "/ws", false, true);
        assertThat(cmd).doesNotContain(CLONE_TOKEN).contains("ORCHARD_GIT_TOKEN");
    }

    @Test
    void cloneStdinIsTokenPlusNewline() {
        assertThat(GroveService.cloneStdin(CLONE_TOKEN))
            .isEqualTo((CLONE_TOKEN + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void cloneStdinAcceptsOneTrailingNewlineOrCrlf() {
        byte[] expected = (CLONE_TOKEN + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(GroveService.cloneStdin(CLONE_TOKEN + "\n")).isEqualTo(expected);
        assertThat(GroveService.cloneStdin(CLONE_TOKEN + "\r\n")).isEqualTo(expected);
    }

    @Test
    void cloneStdinRejectsLineBreaksInsideToken() {
        assertThatThrownBy(() -> GroveService.cloneStdin("abc\rdef")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GroveService.cloneStdin("abc\ndef")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cloneStdinIsNullWithoutToken() {
        assertThat(GroveService.cloneStdin(null)).isNull();
    }

    @Test
    void publicCloneCommandIsUnchanged() {
        assertThat(GroveService.cloneCommand("git", "main", "https://github.com/o/r.git", "/ws", false, false))
            .isEqualTo("git clone --branch 'main' --depth 1 -- 'https://github.com/o/r.git' '/ws'");
    }

    @Test
    void containerTokenCloneKeepsLockdownExceptHelper() {
        String cmd = GroveService.cloneCommand("git", "main", "https://github.com/o/r.git", "/ws", true, true);
        assertThat(cmd).contains("GIT_CONFIG_GLOBAL=/dev/null").contains("core.hooksPath=/dev/null")
            .contains("ORCHARD_GIT_TOKEN").doesNotContain("credential.helper= ");
    }

    private record HelperResult(String out, int exit) {}

    private static HelperResult runCredentialHelper(String op, String input) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("sh", "-c",
            GroveService.CREDENTIAL_HELPER.substring(1) + " \"$@\"", "helper", op);
        pb.environment().put("ORCHARD_GIT_TOKEN", "test-token-123");
        Process p = pb.start();
        try (var os = p.getOutputStream()) {
            os.write(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        return new HelperResult(out, p.waitFor());
    }

    @Test
    void credentialHelperAnswersGetForHttpsGithub() throws Exception {
        HelperResult r = runCredentialHelper("get", "protocol=https\nhost=github.com\n\n");
        assertThat(r.out()).contains("password=test-token-123").contains("username=x-access-token");
        assertThat(r.exit()).isZero();
    }

    @Test
    void credentialHelperIgnoresOtherHosts() throws Exception {
        HelperResult r = runCredentialHelper("get", "protocol=https\nhost=gitlab.com\n\n");
        assertThat(r.out()).isEmpty();
        assertThat(r.exit()).isNotZero();
    }

    @Test
    void credentialHelperIgnoresPlainHttp() throws Exception {
        assertThat(runCredentialHelper("get", "protocol=http\nhost=github.com\n\n").out()).isEmpty();
    }

    @Test
    void credentialHelperIgnoresStoreOperation() throws Exception {
        assertThat(runCredentialHelper("store", "protocol=https\nhost=github.com\n\n").out()).isEmpty();
    }
}
