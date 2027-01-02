package org.orchard.api.service;

import org.orchard.core.model.RouteConnectionDetails.Container;
import org.orchard.core.model.RouteConnectionDetails.Pod;
import org.orchard.core.model.RouteConnectionDetails.Vm;
import org.orchard.core.model.ContainerPlot;
import org.orchard.core.model.EngineContainerPlot;
import org.orchard.core.model.ContainerRuntime;
import org.orchard.core.model.ContainerSpec;
import org.orchard.core.model.Cultivator;
import org.orchard.core.model.Fruit;
import org.orchard.core.model.FruitState;
import org.orchard.core.model.Seed;
import org.orchard.trellis.config.GatewayAddress;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.orchard.core.model.Grove;
import org.orchard.core.model.GroveState;
import org.orchard.core.model.SeedSpec;
import org.orchard.core.model.Plot;
import org.orchard.core.model.PlotState;
import org.orchard.core.model.SeedlingSpec;
import org.orchard.core.model.SshPublicKey;
import org.orchard.core.model.VmPlot;
import org.orchard.core.model.VmSpec;
import org.orchard.core.model.PodPlot;
import org.orchard.nursery.GroveProvider;
import org.orchard.nursery.ProviderInstanceRegistry;
import org.orchard.nursery.container.ContainerGroveProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GatewayGroveServiceTest {

    private static final UUID CONTAINER_ID = UUID.fromString("5d1e7c0a-9b2f-4c3d-8e4f-6a7b8c9d0e1f");

    private static final String KEY =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAINu3uCEBEcYqqjErEWRewbGZw8qrfWt/0inp+HfZR7MR test@orchard.dev";

    @Mock private GroveService groveService;
    @Mock private SshPublicKeyService sshPublicKeyService;
    @Mock private CultivatorService cultivatorService;
    @Mock private ProviderInstanceRegistry registry;

    private GatewayGroveService service;

    @BeforeEach
    void setUp() {
        ContainerGroveProvider container = containerProvider("unix:///run/podman/podman.sock");
        lenient().when(registry.provider(CONTAINER_ID)).thenReturn(container);
        service = new GatewayGroveService(groveService, sshPublicKeyService, cultivatorService,
            new GatewayAddress("localhost", 2222, null), registry, new AcornHealthService(new AcornProperties()));
    }

    private static ContainerGroveProvider containerProvider(String engineUrl) {
        ContainerGroveProvider provider = mock(ContainerGroveProvider.class);
        lenient().when(provider.route(any(), any())).thenAnswer(call -> {
            EngineContainerPlot plot = call.getArgument(0);
            Fruit fruit = call.getArgument(1);
            return new Container(plot.runtime(), fruit.containerId(), fruit.remoteUser(), fruit.workspaceFolder(),
                engineUrl);
        });
        return provider;
    }

    private static Grove routableGrove(UUID groveId, UUID cultivatorId) {
        VmPlot plot = new VmPlot(
            UUID.randomUUID(), groveId, UUID.randomUUID(), "inst-1", PlotState.ROOTED, Instant.now(), Instant.now(),
            "127.0.0.1", 22, List.of(), VmSpec.small()
        );
        // Grove.plant() always mints its own random id, which would leave this grove's id
        // different from groveId (what the test queries getGrove(groveId) with) — construct
        // the record directly so route.get().groveId() actually equals groveId.
        return new Grove(
            groveId, cultivatorId, "demo", "https://github.com/org/demo", "main", null,
            GroveState.FLOURISHING, SeedSpec.AUTO, plot, List.of(), Instant.now(), Instant.now(), null
        );
    }

    private static Cultivator cultivator(UUID id, String email) {
        return new Cultivator(id, email, email, "google", "goog-" + id, null, null, Instant.now(), Instant.now());
    }

    @Test
    void resolveRoute_returnsRouteForRoutableGrove() {
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(routableGrove(groveId, cultivatorId)));

        var route = service.resolveRoute(groveId);

        assertThat(route).isPresent();
        assertThat(route.get().groveId()).isEqualTo(groveId);
        assertThat(route.get().cultivatorId()).isEqualTo(cultivatorId);
        assertThat(route.get().details()).isEqualTo(new Vm("127.0.0.1", 22));
        assertThat(route.get().state()).isEqualTo("FLOURISHING");
    }

    @Test
    void resolveRoute_mapsHostAndSshPort() {
        UUID groveId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(routableGrove(groveId, UUID.randomUUID())));

        var route = service.resolveRoute(groveId).orElseThrow();

        assertThat(route.details()).isEqualTo(new Vm("127.0.0.1", 22));
    }

    private static Grove groveWith(GroveState state, Plot plot) {
        UUID groveId = UUID.randomUUID();
        return new Grove(
            groveId, UUID.randomUUID(), "demo", "https://github.com/org/demo", "main", null,
            state, SeedSpec.AUTO, plot, List.of(), Instant.now(), Instant.now(), null
        );
    }

    private static Grove vmGrove() {
        return groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, "127.0.0.1"));
    }

    private static Grove named(Grove grove, String name) {
        return new Grove(grove.id(), grove.cultivatorId(), name, grove.repositoryUrl(), grove.branch(),
            grove.commitSha(), grove.state(), grove.seedSpec(), grove.plot(), grove.fruits(),
            grove.plantedAt(), grove.lastAccessedAt(), grove.failureReason());
    }

    private static VmPlot vmPlot(PlotState state, String host) {
        return new VmPlot(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "inst-1", state, Instant.now(), Instant.now(),
            host, 22, List.of(), VmSpec.small()
        );
    }

    private static ContainerPlot containerPlot(PlotState state) {
        return new EngineContainerPlot(
            UUID.randomUUID(), UUID.randomUUID(), CONTAINER_ID, "c-1", state, Instant.now(), Instant.now(),
            null, ContainerRuntime.PODMAN, new ContainerSpec(2, 2048)
        , null);
    }

    private static Fruit fruit(FruitState state, String containerId, String user, String folder) {
        Fruit bud = Fruit.bud(UUID.randomUUID(), UUID.randomUUID(),
            Seed.devcontainer().name("f").image("ubuntu").build());
        return bud.withState(state).withContainerDetails(containerId, List.of()).withRemoteEnv(folder, user);
    }

    private static Grove containerGrove(GroveState state, PlotState plotState, Fruit... fruits) {
        return groveWith(state, containerPlot(plotState)).withFruits(List.of(fruits));
    }

    @Test
    void containerGrove_routable_withKindRuntimeContainerId() {
        Grove grove = containerGrove(GroveState.FLOURISHING, PlotState.ROOTED,
            fruit(FruitState.RIPE, "abc123", "vscode", "/workspaces/demo"));
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));

        var route = service.resolveRoute(grove.id()).orElseThrow();

        assertThat(route.details()).isEqualTo(new Container(ContainerRuntime.PODMAN, "abc123", "vscode",
            "/workspaces/demo", "unix:///run/podman/podman.sock"));
        assertThat(route.state()).isEqualTo("FLOURISHING");
        assertThat(service.isRoutable(grove)).isTrue();
    }

    @Test
    void podRouteIsTheProvidersOwn() {
        UUID providerId = UUID.randomUUID();
        PodPlot plot = new PodPlot(UUID.randomUUID(), UUID.randomUUID(), providerId, "grove-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), Path.of("/workspaces/p"),
            new ContainerSpec(2, 2048), null, "groves", "grove-1", 20);
        GroveProvider kubernetes = mock(GroveProvider.class);
        Fruit ripe = fruit(FruitState.RIPE, "groves/grove-1", "vscode", "/w");
        when(kubernetes.route(plot, ripe)).thenReturn(new Pod("groves", "grove-1", "vscode", "/w"));
        when(registry.provider(providerId)).thenReturn(kubernetes);
        Grove grove = groveWith(GroveState.FLOURISHING, plot).withFruits(List.of(ripe));
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));

        var route = service.resolveRoute(grove.id()).orElseThrow();

        assertThat(route.details()).isEqualTo(new Pod("groves", "grove-1", "vscode", "/w"));
    }

    @Test
    void engineUrl_containerRouteCarriesConfigured_vmRouteNull() {
        Grove container = containerGrove(GroveState.FLOURISHING, PlotState.ROOTED,
            fruit(FruitState.RIPE, "abc123", "vscode", "/w"));
        UUID vmGroveId = UUID.randomUUID();
        when(groveService.getGrove(container.id())).thenReturn(Optional.of(container));
        when(groveService.getGrove(vmGroveId)).thenReturn(Optional.of(routableGrove(vmGroveId, UUID.randomUUID())));

        assertThat(service.resolveRoute(container.id()).orElseThrow().details()).isEqualTo(new Container(
            ContainerRuntime.PODMAN, "abc123", "vscode", "/w", "unix:///run/podman/podman.sock"));
        assertThat(service.resolveRoute(vmGroveId).orElseThrow().details()).isInstanceOf(Vm.class);
    }

    @Test
    void containerRoute_engineUrlComesFromThePlotsInstance() {
        UUID otherId = UUID.randomUUID();
        ContainerGroveProvider other = containerProvider("tcp://other-engine:2375");
        when(registry.provider(otherId)).thenReturn(other);
        Fruit ripe = fruit(FruitState.RIPE, "abc123", "vscode", "/w");
        Grove onDefault = containerGrove(GroveState.FLOURISHING, PlotState.ROOTED, ripe);
        ContainerPlot otherPlot = new EngineContainerPlot(UUID.randomUUID(), UUID.randomUUID(), otherId, "c-2",
            PlotState.ROOTED, Instant.now(), Instant.now(), null, ContainerRuntime.DOCKER,
            new ContainerSpec(2, 2048), null);
        Grove onOther = groveWith(GroveState.FLOURISHING, otherPlot).withFruits(List.of(ripe));
        when(groveService.getGrove(onDefault.id())).thenReturn(Optional.of(onDefault));
        when(groveService.getGrove(onOther.id())).thenReturn(Optional.of(onOther));

        assertThat(service.resolveRoute(onDefault.id()).orElseThrow().details())
            .extracting("engineUrl").isEqualTo("unix:///run/podman/podman.sock");
        assertThat(service.resolveRoute(onOther.id()).orElseThrow().details())
            .extracting("engineUrl").isEqualTo("tcp://other-engine:2375");
    }

    @Test
    void containerGrove_dormant_notRoutable() {
        Fruit ripe = fruit(FruitState.RIPE, "abc123", "vscode", "/w");
        assertThat(service.isRoutable(containerGrove(GroveState.DORMANT, PlotState.ROOTED, ripe))).isFalse();
        assertThat(service.isRoutable(containerGrove(GroveState.FLOURISHING, PlotState.DORMANT, ripe))).isFalse();
    }

    @Test
    void containerGrove_noRipeFruit_notRoutable() {
        assertThat(service.isRoutable(containerGrove(GroveState.FLOURISHING, PlotState.ROOTED))).isFalse();
        assertThat(service.isRoutable(containerGrove(GroveState.FLOURISHING, PlotState.ROOTED,
            fruit(FruitState.BUDDING, "abc123", null, null)))).isFalse();
        assertThat(service.isRoutable(containerGrove(GroveState.FLOURISHING, PlotState.ROOTED,
            fruit(FruitState.RIPE, null, null, null)))).isFalse();
    }

    @Test
    void containerGrove_devfileFruit_routable_withNullUser() {
        Grove grove = containerGrove(GroveState.FLOURISHING, PlotState.ROOTED,
            fruit(FruitState.RIPE, "abc123", null, null));
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));

        var route = service.resolveRoute(grove.id()).orElseThrow();

        assertThat(route.details()).isEqualTo(new Container(ContainerRuntime.PODMAN, "abc123", null, null,
            "unix:///run/podman/podman.sock"));
    }

    @Test
    void vmGrove_route_unchanged_kindVm() {
        UUID groveId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(routableGrove(groveId, UUID.randomUUID())));

        var route = service.resolveRoute(groveId).orElseThrow();

        assertThat(route.details()).isEqualTo(new Vm("127.0.0.1", 22));
    }

    @Test
    void connectionString_vmAndContainer_useGateway() {
        Grove vm = groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, "127.0.0.1"));
        Grove container = containerGrove(GroveState.FLOURISHING, PlotState.ROOTED,
            fruit(FruitState.RIPE, "abc123", "vscode", "/w"));

        assertThat(service.connectionString(vm)).contains("ssh -p 2222 " + vm.id() + "@localhost");
        assertThat(service.connectionString(container)).contains("ssh -p 2222 " + container.id() + "@localhost");
    }

    @Test
    void connectionString_followsConfiguredGatewayAddress() {
        var custom = new GatewayGroveService(groveService, sshPublicKeyService, cultivatorService,
            new GatewayAddress("gw.example.com", 12222, null), registry, new AcornHealthService(new AcornProperties()));
        Grove vm = groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, "127.0.0.1"));

        assertThat(custom.connectionString(vm)).contains("ssh -p 12222 " + vm.id() + "@gw.example.com");
    }

    @Test
    void connectionString_neverWeakensHostChecks() {
        Grove vm = groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, "127.0.0.1"));
        Grove container = containerGrove(GroveState.FLOURISHING, PlotState.ROOTED,
            fruit(FruitState.RIPE, "abc123", "vscode", "/w"));

        for (Grove grove : List.of(vm, container)) {
            assertThat(service.connectionString(grove).orElseThrow())
                .doesNotContain("StrictHostKeyChecking", "UserKnownHostsFile", "ForwardAgent", "-i");
        }
    }

    @Test
    void sshConfig_routableGrove_pointsAtTheGateway() {
        Grove vm = groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, "127.0.0.1"));
        Grove container = containerGrove(GroveState.FLOURISHING, PlotState.ROOTED,
            fruit(FruitState.RIPE, "abc123", "vscode", "/w"));

        for (Grove grove : List.of(vm, container)) {
            assertThat(service.sshConfig(grove)).contains("""
                # Orchard Grove: demo
                Host orchard-demo
                  HostName localhost
                  Port 2222
                  User %s
                """.formatted(grove.id()));
        }
    }

    @Test
    void sshConfig_unroutableGrove_isEmpty() {
        assertThat(service.sshConfig(groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, null)))).isEmpty();
    }

    @Test
    void sshConfig_nameWithLineBreaks_staysOnTheCommentLine() {
        Grove grove = named(vmGrove(), "demo\nProxyCommand touch /tmp/x\r\nHost *");

        String[] lines = service.sshConfig(grove).orElseThrow().split("\n");

        assertThat(lines).hasSize(5);
        assertThat(lines[1]).startsWith("Host orchard-");
        assertThat(lines[2]).isEqualTo("  HostName localhost");
        assertThat(lines[3]).isEqualTo("  Port 2222");
        assertThat(lines[4]).isEqualTo("  User " + grove.id());
        for (String line : lines) {
            assertThat(line).doesNotStartWith("ProxyCommand");
            assertThat(line.trim()).isNotEqualTo("Host *");
        }
    }

    @Test
    void sshConfig_hostAlias_replacesEverythingButLettersDigitsAndHyphens() {
        Grove grove = named(vmGrove(), "my repo/feat_x.y");

        assertThat(service.sshConfig(grove).orElseThrow()).contains("\nHost orchard-my-repo-feat-x-y\n");
    }

    @Test
    void sshConfig_neverWeakensHostChecks() {
        Grove vm = groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, "127.0.0.1"));
        Grove container = containerGrove(GroveState.FLOURISHING, PlotState.ROOTED,
            fruit(FruitState.RIPE, "abc123", "vscode", "/w"));

        for (Grove grove : List.of(vm, container)) {
            assertThat(service.sshConfig(grove).orElseThrow())
                .doesNotContain("StrictHostKeyChecking", "UserKnownHostsFile", "ForwardAgent", "IdentityFile");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7})
    void connectionString_presentIffRoutable(int index) {
        Fruit ripe = fruit(FruitState.RIPE, "abc123", "vscode", "/w");
        List<Grove> groves = List.of(
            groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, "127.0.0.1")),
            groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, null)),
            groveWith(GroveState.DORMANT, vmPlot(PlotState.ROOTED, "127.0.0.1")),
            containerGrove(GroveState.FLOURISHING, PlotState.ROOTED, ripe),
            containerGrove(GroveState.FLOURISHING, PlotState.DORMANT, ripe),
            containerGrove(GroveState.DORMANT, PlotState.ROOTED, ripe),
            containerGrove(GroveState.FLOURISHING, PlotState.ROOTED),
            groveWith(GroveState.FLOURISHING, null));
        Grove grove = groves.get(index);

        assertThat(service.connectionString(grove).isPresent()).isEqualTo(service.isRoutable(grove));
    }

    @Test
    void isRoutable_dormantGroveWithRootedVmPlot_false() {
        assertThat(service.isRoutable(groveWith(GroveState.DORMANT, vmPlot(PlotState.ROOTED, "127.0.0.1")))).isFalse();
    }

    @Test
    void isRoutable_flourishingRootedVmPlotWithHost_true() {
        assertThat(service.isRoutable(groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, "127.0.0.1")))).isTrue();
    }

    @Test
    void isRoutable_flourishingWitheredVmPlot_false() {
        assertThat(service.isRoutable(groveWith(GroveState.FLOURISHING, vmPlot(PlotState.WITHERED, "127.0.0.1")))).isFalse();
    }

    @Test
    void isRoutable_flourishingNullHost_false() {
        assertThat(service.isRoutable(groveWith(GroveState.FLOURISHING, vmPlot(PlotState.ROOTED, null)))).isFalse();
    }

    @Test
    void resolveRoute_emptyForUnknownGrove() {
        UUID groveId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.empty());

        assertThat(service.resolveRoute(groveId)).isEmpty();
    }

    @Test
    void resolveRoute_emptyWhenPlotMissing() {
        UUID cultivatorId = UUID.randomUUID();
        Grove grove = Grove.plant(cultivatorId, "demo", "https://github.com/org/demo", "main")
            .withState(GroveState.PLANTING);
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));

        assertThat(service.resolveRoute(grove.id())).isEmpty();
    }

    @Test
    void resolveRoute_emptyWhenPlotNotRooted() {
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        VmPlot germinating = VmPlot.germinate(groveId, UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        Grove grove = Grove.plant(cultivatorId, "demo", "https://github.com/org/demo", "main")
            .withPlot(germinating)
            .withState(GroveState.GROWING);
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(grove));

        assertThat(service.resolveRoute(groveId)).isEmpty();
    }

    @Test
    void exists_delegatesToGroveService() {
        UUID groveId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.empty());
        assertThat(service.exists(groveId)).isFalse();

        when(groveService.getGrove(groveId))
            .thenReturn(Optional.of(routableGrove(groveId, UUID.randomUUID())));
        assertThat(service.exists(groveId)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLEARING", "CLEARED", "ORPHANED"})
    void agentAccess_clearingStatesAreCleared(String state) {
        Grove grove = groveWith(GroveState.valueOf(state), vmPlot(PlotState.ROOTED, "127.0.0.1"));
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));

        assertThat(service.agentAccess(grove.id())).isEqualTo(GatewayGroveService.AgentAccess.CLEARED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PREPARING", "PLANTING", "GROWING", "FLOURISHING", "DORMANT", "BLIGHTED"})
    void agentAccess_otherStatesAreAllowed_evenBeforeFlourishing(String state) {
        Grove grove = groveWith(GroveState.valueOf(state), vmPlot(PlotState.ROOTED, "127.0.0.1"));
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));

        assertThat(service.agentAccess(grove.id())).isEqualTo(GatewayGroveService.AgentAccess.ALLOWED);
    }

    @Test
    void agentAccess_unknownGroveIsUnknown() {
        UUID groveId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.empty());

        assertThat(service.agentAccess(groveId)).isEqualTo(GatewayGroveService.AgentAccess.UNKNOWN);
    }

    @Test
    void listKeys_delegatesAndMaps() {
        UUID cultivatorId = UUID.randomUUID();
        SshPublicKey key = SshPublicKey.register(cultivatorId, "laptop", KEY);
        when(sshPublicKeyService.listForCultivator(cultivatorId)).thenReturn(List.of(key));

        var keys = service.listKeys(cultivatorId);

        assertThat(keys).hasSize(1);
        assertThat(keys.get(0).id()).isEqualTo(key.id());
        assertThat(keys.get(0).name()).isEqualTo("laptop");
        assertThat(keys.get(0).publicKey()).isEqualTo(KEY);
        assertThat(keys.get(0).fingerprint()).isEqualTo(key.fingerprint());
    }

    @Test
    void authorizeOwner_allowsOwnerEmail() {
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(routableGrove(groveId, cultivatorId)));
        when(cultivatorService.findByEmail("alice@example.com"))
            .thenReturn(Optional.of(cultivator(cultivatorId, "alice@example.com")));

        var route = service.authorizeOwner(groveId, "alice@example.com");

        assertThat(route).isPresent();
        assertThat(route.get().groveId()).isEqualTo(groveId);
    }

    @Test
    void authorizeOwner_rejectsUnknownEmail() {
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(routableGrove(groveId, cultivatorId)));
        when(cultivatorService.findByEmail("nobody@example.com")).thenReturn(Optional.empty());

        assertThat(service.authorizeOwner(groveId, "nobody@example.com")).isEmpty();
    }

    @Test
    void authorizeOwner_rejectsNonOwnerEmail() {
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(routableGrove(groveId, cultivatorId)));
        when(cultivatorService.findByEmail("bob@example.com"))
            .thenReturn(Optional.of(cultivator(UUID.randomUUID(), "bob@example.com")));

        assertThat(service.authorizeOwner(groveId, "bob@example.com")).isEmpty();
    }

    @Test
    void authorizeOwner_rejectsNotRoutableGrove() {
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        Grove grove = Grove.plant(cultivatorId, "demo", "https://github.com/org/demo", "main")
            .withState(GroveState.PLANTING);
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(grove));

        assertThat(service.authorizeOwner(groveId, "alice@example.com")).isEmpty();
    }

    @Test
    void reportAgentConnection_refusesAnUnknownGrove() {
        UUID groveId = UUID.randomUUID();
        when(groveService.getGrove(groveId)).thenReturn(Optional.empty());

        assertThat(service.reportAgentConnection(groveId, true)).isFalse();

        when(groveService.getGrove(groveId)).thenReturn(Optional.of(
            Grove.plant(UUID.randomUUID(), "demo", "https://github.com/org/demo", "main")));
        assertThat(service.reportAgentConnection(groveId, true)).isTrue();
    }
}
