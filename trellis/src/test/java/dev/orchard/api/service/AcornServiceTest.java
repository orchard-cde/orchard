package dev.orchard.api.service;

import dev.orchard.core.model.ContainerPlot;
import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.EngineContainerPlot;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.FruitState;
import dev.orchard.core.model.Grove;
import dev.orchard.core.model.GroveState;
import dev.orchard.core.model.Plot;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.core.model.Seed;
import dev.orchard.core.model.SeedSpec;
import dev.orchard.core.model.VmPlot;
import dev.orchard.core.model.VmSpec;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ExecTarget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AcornServiceTest {

    private static final byte[] FAKE_BINARY = "fake-acorn-binary".getBytes(StandardCharsets.UTF_8);
    private static final String SECRET = "the-per-grove-secret";

    /** Records every command and stdin payload; answers the arch/home probes by content. */
    static final class RecordingRunner implements CommandRunner {
        record Call(String command, byte[] stdin) {}

        final List<Call> calls = new ArrayList<>();
        String architecture = "amd64";

        private String answer(String command) {
            if (command.contains("{{.Config.Image}}")) {
                return "sha256:the-image\n";
            }
            if (command.contains("{{.Architecture}}")) {
                return architecture + "\n";
            }
            if (command.contains("getent passwd")) {
                return "/home/vscode\n";
            }
            if (command.contains("id -un")) {
                return "vscode\n";
            }
            return "";
        }

        @Override
        public String execute(String command) {
            calls.add(new Call(command, null));
            return answer(command);
        }

        @Override
        public String execute(String command, long timeoutSeconds) {
            calls.add(new Call(command, null));
            return answer(command);
        }

        @Override
        public String execute(String command, byte[] stdin, long timeoutSeconds) {
            calls.add(new Call(command, stdin));
            return answer(command);
        }

        @Override
        public void executeStreaming(String command, Consumer<String> lineConsumer, long timeoutSeconds) {
            calls.add(new Call(command, null));
        }

        List<String> commands() {
            return calls.stream().map(Call::command).toList();
        }

        List<byte[]> stdins() {
            return calls.stream().map(Call::stdin).filter(java.util.Objects::nonNull).toList();
        }
    }

    private final UUID groveId = UUID.randomUUID();
    private final UUID plotId = UUID.randomUUID();
    private final FenceAgentClient fence = mock(FenceAgentClient.class);
    private final GroveProvider provider = mock(GroveProvider.class);
    private final RecordingRunner runner = new RecordingRunner();
    private final List<String> requestedArches = new ArrayList<>();

    private AcornProperties properties;
    private AcornService service;

    @BeforeEach
    void setUp() {
        properties = new AcornProperties();
        properties.setEnabled(true);
        service = new AcornService(properties, fence, arch -> {
            requestedArches.add(arch);
            return Optional.of(FAKE_BINARY);
        });
        when(fence.issue(groveId)).thenReturn(SECRET);
    }

    private EngineContainerPlot enginePlot() {
        return new EngineContainerPlot(plotId, groveId, UUID.randomUUID(), "handle", PlotState.ROOTED,
            Instant.now(), Instant.now(), Path.of("/plots/" + plotId), ContainerRuntime.PODMAN,
            new ContainerSpec(2, 2048), "vscode");
    }

    private Grove groveWith(Plot plot) {
        return new Grove(groveId, UUID.randomUUID(), "demo", "https://github.com/org/demo", "main", null,
            GroveState.FLOURISHING, SeedSpec.AUTO, plot, List.of(), Instant.now(), Instant.now(), null);
    }

    private Fruit ripeFruit() {
        Fruit bud = Fruit.bud(groveId, plotId, Seed.devcontainer().name("f").image("ubuntu").build());
        return bud.withState(FruitState.RIPE)
            .withContainerDetails("container-1", List.of())
            .withRemoteEnv("/workspaces/app", "vscode");
    }

    private void stubEngineTarget(EngineContainerPlot plot) {
        when(provider.execTarget(plot)).thenReturn(new ExecTarget(runner, "/ws", plot.id(), ContainerRuntime.PODMAN));
    }

    @Test
    void start_installsBinaryAndConfigOverStdin_andStartsDetached() {
        EngineContainerPlot plot = enginePlot();
        stubEngineTarget(plot);
        when(provider.acornGatewayUrl(plot)).thenReturn("wss://gw.example:8443/acorn/v1/connect");

        service.start(provider, groveWith(plot), ripeFruit());

        verify(fence).issue(groveId);
        assertThat(requestedArches).containsExactly("amd64");

        // The secret appears only inside a stdin payload, never on a command line.
        assertThat(runner.commands()).noneMatch(c -> c.contains(SECRET));
        assertThat(runner.stdins()).anySatisfy(stdin ->
            assertThat(new String(stdin, StandardCharsets.UTF_8))
                .contains("\"secret\":\"" + SECRET + "\"")
                .contains("\"url\":\"wss://gw.example:8443/acorn/v1/connect\"")
                .contains("\"groveId\":\"" + groveId + "\""));
        assertThat(runner.stdins()).anySatisfy(stdin -> assertThat(stdin).isEqualTo(FAKE_BINARY));

        // Files are installed as the remote user over stdin, via temp-then-rename.
        assertThat(runner.commands()).anyMatch(c -> c.contains("'exec' '-i'") && c.contains("'-u' 'vscode'") && c.contains("mv -f"));
        assertThat(runner.commands()).anyMatch(c -> c.contains("~/.orchard-acorn") || c.contains("/home/vscode/.orchard-acorn"));

        // The daemon starts detached.
        assertThat(runner.commands().get(runner.commands().size() - 1))
            .contains("'exec' '-d'")
            .contains("daemon")
            .contains("--config");
    }

    @Test
    void start_withoutProviderGatewayUrl_usesTheDefault() {
        EngineContainerPlot plot = enginePlot();
        stubEngineTarget(plot);

        service.start(provider, groveWith(plot), ripeFruit());

        assertThat(runner.stdins()).anySatisfy(stdin ->
            assertThat(new String(stdin, StandardCharsets.UTF_8))
                .contains("\"url\":\"" + AcornService.DEFAULT_GATEWAY_URL + "\""));
    }

    @Test
    void start_disabled_runsNothing() {
        properties.setEnabled(false);
        EngineContainerPlot plot = enginePlot();

        service.start(provider, groveWith(plot), ripeFruit());

        assertThat(runner.calls).isEmpty();
        verifyNoInteractions(fence, provider);
    }

    @Test
    void start_vmGrove_runsNothing() {
        VmPlot plot = new VmPlot(plotId, groveId, UUID.randomUUID(), "inst-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), "127.0.0.1", 22, List.of(), VmSpec.small());

        service.start(provider, groveWith(plot), ripeFruit());

        assertThat(runner.calls).isEmpty();
        verifyNoInteractions(fence);
        verify(provider, never()).execTarget(any());
    }

    @Test
    void start_podGrove_runsNothing() {
        PodPlot plot = new PodPlot(plotId, groveId, UUID.randomUUID(), "grove-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), Path.of("/workspaces/p"), new ContainerSpec(2, 2048),
            null, "groves", "grove-1", 20);

        service.start(provider, groveWith(plot), ripeFruit());

        assertThat(runner.calls).isEmpty();
        verifyNoInteractions(fence);
        verify(provider, never()).execTarget(any());
    }

    @Test
    void start_unknownArch_failsNamingIt_beforeIssuingAnySecret() {
        runner.architecture = "riscv64";
        EngineContainerPlot plot = enginePlot();
        stubEngineTarget(plot);

        assertThatThrownBy(() -> service.start(provider, groveWith(plot), ripeFruit()))
            .hasMessageContaining("riscv64");
        verify(fence, never()).issue(any());
    }

    @Test
    void revoke_enabled_deletesTheGroveSecret() {
        service.revoke(groveId);

        verify(fence).revoke(groveId);
    }

    @Test
    void revoke_disabled_doesNothing() {
        properties.setEnabled(false);

        service.revoke(groveId);

        verifyNoInteractions(fence);
    }

    @Test
    void revoke_fenceDown_doesNotThrow() {
        doThrow(new IllegalStateException("fence down")).when(fence).revoke(groveId);

        assertThatCode(() -> service.revoke(groveId)).doesNotThrowAnyException();
    }
}
