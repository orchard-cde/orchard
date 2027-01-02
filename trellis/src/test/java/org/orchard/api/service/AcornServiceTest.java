package org.orchard.api.service;

import org.orchard.core.model.ContainerPlot;
import org.orchard.core.model.ContainerRuntime;
import org.orchard.core.model.ContainerSpec;
import org.orchard.core.model.EngineContainerPlot;
import org.orchard.core.model.Fruit;
import org.orchard.core.model.FruitState;
import org.orchard.core.model.Grove;
import org.orchard.core.model.GroveState;
import org.orchard.core.model.Plot;
import org.orchard.core.model.PlotState;
import org.orchard.core.model.PodPlot;
import org.orchard.core.model.Seed;
import org.orchard.core.model.SeedSpec;
import org.orchard.core.model.VmPlot;
import org.orchard.core.model.VmSpec;
import org.orchard.nursery.GroveProvider;
import org.orchard.vine.CommandRunner;
import org.orchard.vine.ExecTarget;
import org.orchard.vine.LocalCommandRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.orchard.trellis.config.GatewayAddress;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
        String liveness = "alive\n";

        private String answer(String command) {
            if (command.contains("/proc/")) {
                return liveness;
            }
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
    private GatewayAddress gateway;
    private AcornService service;

    @BeforeEach
    void setUp() {
        properties = new AcornProperties();
        gateway = new GatewayAddress("localhost", 2222, "wss://gw.example:8443/acorn/v1/connect");
        properties.setEnabled(true);
        service = new AcornService(properties, gateway, fence, arch -> {
            requestedArches.add(arch);
            return FAKE_BINARY;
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

        // The daemon starts detached, logging to a file, and is then checked to be alive.
        int last = runner.commands().size() - 1;
        assertThat(runner.commands().get(last - 1))
            .contains("'exec' '-d'")
            .contains("daemon")
            .contains("--config")
            .contains("daemon.log");
        assertThat(runner.commands().get(last)).contains("daemon.pid").contains("/proc/");
    }

    @Test
    void start_daemonDeadAfterStart_throwsWithItsLog() {
        runner.liveness = "dead\nx509: certificate signed by unknown authority\n";
        EngineContainerPlot plot = enginePlot();
        stubEngineTarget(plot);

        assertThatThrownBy(() -> service.start(provider, groveWith(plot), ripeFruit()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("exited")
            .hasMessageContaining("unknown authority");
    }

    @Test
    void twoStarts_deliverTwoSecrets() {
        when(fence.issue(groveId)).thenReturn("first-secret", "second-secret");
        EngineContainerPlot plot = enginePlot();
        stubEngineTarget(plot);

        service.start(provider, groveWith(plot), ripeFruit());
        service.start(provider, groveWith(plot), ripeFruit());

        assertThat(runner.stdins().stream().map(b -> new String(b, StandardCharsets.UTF_8))
                .filter(s -> s.startsWith("{")))
            .satisfiesExactly(
                first -> assertThat(first).contains("\"secret\":\"first-secret\""),
                second -> assertThat(second).contains("\"secret\":\"second-secret\""));
    }

    /**
     * Runs the real in-container scripts in a local shell: {@code podman exec} is a stand-in that
     * drops its flags, runs the argv here and answers {@code getent} with a temp home.
     */
    private ExecTarget localShellTarget(EngineContainerPlot plot, Path root) throws IOException {
        Path bin = Files.createDirectories(root.resolve("bin"));
        executable(bin.resolve("getent"), "#!/bin/sh\necho 'u:x:1:1::" + root.resolve("home") + ":/bin/sh'\n");
        Path podman = executable(bin.resolve("podman"), """
            #!/bin/sh
            case "$1" in
              inspect) echo img; exit 0 ;;
              image) echo amd64; exit 0 ;;
            esac
            shift
            detach=
            while :; do
              case "$1" in
                -d) detach=1; shift ;;
                -i) shift ;;
                -u) shift 2 ;;
                *) break ;;
              esac
            done
            shift
            PATH=%s:$PATH
            umask 022
            if [ -n "$detach" ]; then "$@" </dev/null >/dev/null 2>&1 & exit 0; fi
            exec "$@"
            """.formatted(bin));
        LocalCommandRunner shell = new LocalCommandRunner();
        CommandRunner rewriting = new CommandRunner() {
            private String local(String command) {
                return command.replaceFirst("^'?podman'?", podman.toString());
            }

            @Override
            public String execute(String command) throws IOException, InterruptedException {
                return shell.execute(local(command));
            }

            @Override
            public String execute(String command, long timeout) throws IOException, InterruptedException {
                return shell.execute(local(command), timeout);
            }

            @Override
            public String execute(String command, byte[] stdin, long timeout)
                    throws IOException, InterruptedException {
                return shell.execute(local(command), stdin, timeout);
            }

            @Override
            public void executeStreaming(String command, Consumer<String> consumer, long timeout) {
                throw new UnsupportedOperationException();
            }
        };
        return new ExecTarget(rewriting, "/ws", plot.id(), ContainerRuntime.PODMAN);
    }

    private static Path executable(Path path, String content) throws IOException {
        Files.writeString(path, content);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
        return path;
    }

    private AcornService serviceWithBinary(String script) {
        return new AcornService(properties, gateway, fence, arch -> script.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void start_inARealShell_reportsADaemonThatDiesAtStart(@TempDir Path root) throws Exception {
        EngineContainerPlot plot = enginePlot();
        ExecTarget target = localShellTarget(plot, root);
        when(provider.execTarget(plot)).thenReturn(target);

        assertThatThrownBy(() -> serviceWithBinary("#!/bin/sh\necho 'bad gateway url' >&2\nexit 1\n")
                .start(provider, groveWith(plot), ripeFruit()))
            .hasMessageContaining("exited")
            .hasMessageContaining("bad gateway url");
    }

    @Test
    void start_inARealShell_leavesARunningDaemonAndPrivateFiles(@TempDir Path root) throws Exception {
        EngineContainerPlot plot = enginePlot();
        ExecTarget target = localShellTarget(plot, root);
        when(provider.execTarget(plot)).thenReturn(target);
        Path dir = root.resolve("home/.orchard-acorn");

        try {
            serviceWithBinary("#!/bin/sh\nwhile :; do sleep 1; done\n")
                .start(provider, groveWith(plot), ripeFruit());

            assertThat(Files.getPosixFilePermissions(dir.resolve("config.json")))
                .isEqualTo(PosixFilePermissions.fromString("rw-------"));
            assertThat(Files.getPosixFilePermissions(dir))
                .isEqualTo(PosixFilePermissions.fromString("rwx------"));
        } finally {
            stopDaemon(dir);
        }
    }

    @Test
    void start_restrictsTheUmaskOnlyForAcornsOwnFiles() {
        EngineContainerPlot plot = enginePlot();
        stubEngineTarget(plot);

        service.start(provider, groveWith(plot), ripeFruit());

        assertThat(runner.commands()).filteredOn(c -> c.contains("config.json") && c.contains("mv -f"))
            .singleElement().asString()
            .containsSubsequence("umask 077;", "cat > ", "chmod 0600");

        // Only the sub-shell creating the pid and log files is restricted, not the daemon.
        assertThat(runner.commands()).filteredOn(c -> c.contains("'exec' '-d'"))
            .singleElement().asString()
            .containsSubsequence("(umask 077; echo $$ > ", "daemon.pid", ": > ", "daemon.log", "); exec ", "daemon --config")
            .containsOnlyOnce("umask");
    }

    @Test
    void start_inARealShell_doesNotHandItsUmaskToTheDaemon(@TempDir Path root) throws Exception {
        EngineContainerPlot plot = enginePlot();
        ExecTarget target = localShellTarget(plot, root);
        when(provider.execTarget(plot)).thenReturn(target);
        Path dir = root.resolve("home/.orchard-acorn");

        try {
            serviceWithBinary("#!/bin/sh\numask > \"$0.umask\"\nwhile :; do sleep 1; done\n")
                .start(provider, groveWith(plot), ripeFruit());

            assertThat(Files.readString(dir.resolve("orchard-acorn.umask")).trim()).isEqualTo("0022");
            for (String own : List.of("config.json", "daemon.log", "daemon.pid")) {
                assertThat(Files.getPosixFilePermissions(dir.resolve(own))).as(own)
                    .isEqualTo(PosixFilePermissions.fromString("rw-------"));
            }
        } finally {
            stopDaemon(dir);
        }
    }

    private static void stopDaemon(Path dir) throws IOException {
        Path pid = dir.resolve("daemon.pid");
        if (Files.exists(pid)) {
            ProcessHandle.of(Long.parseLong(Files.readString(pid).trim())).ifPresent(ProcessHandle::destroy);
        }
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
    void start_noBinaryAvailable_failsSayingWhy_beforeIssuingAnySecret() {
        EngineContainerPlot plot = enginePlot();
        stubEngineTarget(plot);
        service = new AcornService(properties, gateway, fence, arch -> {
            throw new IllegalStateException("could not download it");
        });

        assertThatThrownBy(() -> service.start(provider, groveWith(plot), ripeFruit()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(groveId.toString())
            .hasMessageContaining("could not download it");
        verifyNoInteractions(fence);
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
