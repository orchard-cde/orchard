package org.orchard.api.dto;

import org.orchard.core.model.*;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

class GroveResponseTest {

    private static final UUID QEMU_ID = UUID.fromString("8fb1a293-c435-46e7-9013-7e8f90011223");
    private static final UUID DOCKER_ID = UUID.fromString("90c2b3a4-d546-47f8-a124-8f9001122334");
    private static final Function<UUID, Optional<String>> NO_NAMES = id -> Optional.empty();

    @Test
    void fromModel_mapsAllFields() {
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        VmPlot plot = vmPlot(groveId);

        Seed seed = Seed.devcontainer().name("test").image("ubuntu").build();
        Fruit fruit = Fruit.bud(groveId, plot.id(), seed).withState(FruitState.RIPE)
            .withContainerDetails("abc123", List.of(new Fruit.PortMapping(8080, 8080, "tcp")));

        Grove grove = new Grove(
            groveId, cultivatorId, "my-grove", "https://github.com/user/repo", "main",
            "abc1234", GroveState.FLOURISHING, SeedSpec.AUTO, plot, List.of(fruit),
            Instant.now(), Instant.now(), null
        );

        GroveResponse response = GroveResponse.fromModel(grove, null, NO_NAMES);

        assertThat(response.id()).isEqualTo(groveId);
        assertThat(response.name()).isEqualTo("my-grove");
        assertThat(response.repositoryUrl()).isEqualTo("https://github.com/user/repo");
        assertThat(response.branch()).isEqualTo("main");
        assertThat(response.commitSha()).isEqualTo("abc1234");
        assertThat(response.state()).isEqualTo(GroveState.FLOURISHING);
        assertThat(response.plot().id()).isEqualTo(plot.id());
        assertThat(response.fruits()).hasSize(1);
        assertThat(response.fruits().getFirst().state()).isEqualTo("RIPE");
        assertThat(response.fruits().getFirst().containerId()).isEqualTo("abc123");
    }

    @Test
    void fromModel_carriesTheGivenConnectionString() {
        assertThat(GroveResponse.fromModel(grove(), "ssh -p 2222 x@localhost", NO_NAMES).sshConnectionString())
            .isEqualTo("ssh -p 2222 x@localhost");
        assertThat(GroveResponse.fromModel(grove(), null, NO_NAMES).sshConnectionString()).isNull();
    }

    @Test
    void fromModel_carriesWarnings() {
        SecretWarning warning = new SecretWarning("GITHUB_TOKEN", "token", "https://docs.example/t");

        GroveResponse response = GroveResponse.fromModel(grove(), null, List.of(warning), NO_NAMES);

        assertThat(response.missingSecrets()).containsExactly(warning);
    }

    @Test
    void fromModel_twoArg_isEmptyList() {
        assertThat(GroveResponse.fromModel(grove(), null, NO_NAMES).missingSecrets()).isNotNull().isEmpty();
    }

    @Test
    void fromModel_vmPlot() {
        Grove grove = grove().withPlot(vmPlot(UUID.randomUUID()));

        PlotInfo plot = GroveResponse.fromModel(grove, null, NO_NAMES).plot();

        assertThat(plot.kind()).isEqualTo(PlotKind.VM);
        assertThat(plot.state()).isEqualTo(PlotState.ROOTED);
        assertThat(plot.providerId()).isEqualTo(QEMU_ID);
        assertThat(plot.providerName()).isNull();
        assertThat(plot.host()).isEqualTo("192.168.1.1");
        assertThat(plot.sshPort()).isEqualTo(2222);
        assertThat(plot.cpuCores()).isEqualTo(2);
        assertThat(plot.memoryMb()).isEqualTo(4096);
        assertThat(plot.diskGb()).isEqualTo(50);
        assertThat(plot.runtime()).isNull();
    }

    @Test
    void fromModel_containerPlot() {
        Grove grove = grove().withPlot(containerPlot(UUID.randomUUID()));

        PlotInfo plot = GroveResponse.fromModel(grove, null, NO_NAMES).plot();

        assertThat(plot.kind()).isEqualTo(PlotKind.CONTAINER);
        assertThat(plot.providerId()).isEqualTo(DOCKER_ID);
        assertThat(plot.runtime()).isEqualTo(ContainerRuntime.PODMAN);
        assertThat(plot.cpuCores()).isEqualTo(2);
        assertThat(plot.memoryMb()).isEqualTo(4096);
        assertThat(plot.host()).isNull();
        assertThat(plot.sshPort()).isNull();
        assertThat(plot.diskGb()).isNull();
    }

    @Test
    void fromModel_resolvesTheProviderNameThroughTheGivenFunction() {
        Grove grove = grove().withPlot(vmPlot(UUID.randomUUID()));

        PlotInfo plot = GroveResponse.fromModel(grove, null,
            id -> id.equals(QEMU_ID) ? Optional.of("qemu-local") : Optional.empty()).plot();

        assertThat(plot.providerName()).isEqualTo("qemu-local");
    }

    @Test
    void fromModel_nullPlot_nullPlotInfo() {
        GroveResponse response = GroveResponse.fromModel(grove(), null, NO_NAMES);

        assertThat(response.plot()).isNull();
    }

    @Test
    void json_hasPlotNotSeedling_andNoSecrets() {
        VmPlot plot = vmPlot(UUID.randomUUID()).withAuthorizedKeys(List.of("ssh-ed25519 AAAA secret"));

        String json = JsonMapper.builder().build()
            .writeValueAsString(GroveResponse.fromModel(grove().withPlot(plot), null, NO_NAMES));

        assertThat(json).contains("\"plot\"");
        assertThat(json).doesNotContain("\"seedling\"", "authorizedKeys", "providerHandle", "inst-1");
    }

    @Test
    void fromModel_handlesEmptyFruits() {
        Grove grove = Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main");

        GroveResponse response = GroveResponse.fromModel(grove, null, NO_NAMES);

        assertThat(response.fruits()).isEmpty();
    }

    @Test
    void primaryFruit_returnsFirstFruit() {
        GroveResponse.FruitInfo fruit1 = new GroveResponse.FruitInfo(
            UUID.randomUUID(), "RIPE", "abc", "container-1", "web");
        GroveResponse.FruitInfo fruit2 = new GroveResponse.FruitInfo(
            UUID.randomUUID(), "RIPE", "def", "container-2", "db");

        GroveResponse response = new GroveResponse(
            UUID.randomUUID(), "test", "url", "main", null,
            GroveState.FLOURISHING, null, null, List.of(fruit1, fruit2),
            Instant.now(), Instant.now(), List.of(), null, null
        );

        assertThat(response.primaryFruit()).isEqualTo(fruit1);
    }

    @Test
    void primaryFruit_returnsNullWhenEmpty() {
        GroveResponse response = new GroveResponse(
            UUID.randomUUID(), "test", "url", "main", null,
            GroveState.PREPARING, null, null, List.of(),
            Instant.now(), Instant.now(), List.of(), null, null
        );

        assertThat(response.primaryFruit()).isNull();
    }

    @Test
    void primaryFruit_returnsNullWhenNull() {
        GroveResponse response = new GroveResponse(
            UUID.randomUUID(), "test", "url", "main", null,
            GroveState.PREPARING, null, null, null,
            Instant.now(), Instant.now(), List.of(), null, null
        );

        assertThat(response.primaryFruit()).isNull();
    }

    private static Grove grove() {
        return Grove.plant(UUID.randomUUID(), "test", "https://github.com/user/repo", "main");
    }

    private static VmPlot vmPlot(UUID groveId) {
        return new VmPlot(UUID.randomUUID(), groveId, QEMU_ID, "inst-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), "192.168.1.1", 2222, List.of(), VmSpec.small());
    }

    private static ContainerPlot containerPlot(UUID groveId) {
        return new EngineContainerPlot(UUID.randomUUID(), groveId, DOCKER_ID, "c-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), Path.of("/srv/groves/g1"), ContainerRuntime.PODMAN,
            new ContainerSpec(2, 4096), null);
    }
}
