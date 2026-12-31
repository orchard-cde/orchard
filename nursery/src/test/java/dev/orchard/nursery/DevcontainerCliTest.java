package dev.orchard.nursery;

import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ContainerLabels;
import dev.orchard.vine.ExecTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Validates that {@link DevcontainerCli} correctly parses the {@code @devcontainers/cli}
 * JSON stream and surfaces every line to the raw-line consumer. Drives the CLI through
 * a {@link CannedRunner} fake — no real SSH or CLI involvement.
 */
class DevcontainerCliTest {

    /** In-process fake that replays a canned list of JSON lines to the streaming consumer. */
    static class CannedRunner implements CommandRunner {
        private final List<String> lines;
        private final int exitCode;
        CannedRunner(List<String> lines, int exitCode) { this.lines = lines; this.exitCode = exitCode; }

        @Override
        public String execute(String c) throws IOException { throw new UnsupportedOperationException(); }

        @Override
        public String execute(String c, long timeoutSeconds) { return ""; }

        @Override
        public java.util.Optional<String> readFile(String p) { return java.util.Optional.empty(); }

        @Override
        public void executeStreaming(String c, Consumer<String> consumer, long timeoutSeconds) throws IOException {
            lines.forEach(consumer);
            if (exitCode != 0) {
                throw new IOException("canned exit " + exitCode);
            }
        }
    }

    /** In-process fake that records every command it is asked to run. */
    private static CommandRunner stubRunnerCapturing(List<String> calls) {
        return new CommandRunner() {
            @Override
            public String execute(String c) {
                calls.add(c);
                return "";
            }

            @Override
            public String execute(String c, long timeoutSeconds) {
                calls.add(c);
                return "";
            }

            @Override
            public java.util.Optional<String> readFile(String p) { return java.util.Optional.empty(); }

            @Override
            public void executeStreaming(String c, Consumer<String> consumer, long timeoutSeconds) {
                calls.add(c);
                consumer.accept("{\"outcome\":\"success\",\"containerId\":\"abc123\","
                    + "\"remoteUser\":\"vscode\",\"remoteWorkspaceFolder\":\"/workspace\"}");
            }
        };
    }

    private static final UUID PLOT_ID = UUID.randomUUID();

    private static ExecTarget target(CommandRunner runner, String workspacePath) {
        return target(runner, workspacePath, ContainerRuntime.DOCKER);
    }

    private static ExecTarget target(CommandRunner runner, String workspacePath, ContainerRuntime runtime) {
        return new ExecTarget(runner, workspacePath, PLOT_ID, runtime);
    }

    private static DevcontainerCli cliFor() {
        return new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 0, 0));
    }

    @Test
    void up_podman_passesDockerPath() throws Exception {
        var calls = new ArrayList<String>();
        cliFor().up(target(stubRunnerCapturing(calls), "/ws", ContainerRuntime.PODMAN),
            UUID.randomUUID(), "my-fruit", line -> {});

        assertThat(calls).anyMatch(c -> c.startsWith("devcontainer up") && c.contains(" --docker-path podman"));
    }

    @Test
    void up_docker_omitsDockerPath() throws Exception {
        var calls = new ArrayList<String>();
        cliFor().up(target(stubRunnerCapturing(calls), "/ws"), UUID.randomUUID(), "my-fruit", line -> {});

        assertThat(calls).noneMatch(c -> c.contains("--docker-path") || c.contains("--docker-compose-path"));
    }

    @Test
    void up_podman_withPodmanCompose_passesComposePath() throws Exception {
        var calls = new ArrayList<String>();
        CommandRunner runner = new CannedRunner(List.of("{\"outcome\":\"success\",\"containerId\":\"abc123\"}"), 0) {
            @Override
            public String execute(String c) {
                calls.add(c);
                return "/usr/bin/podman-compose\n";
            }

            @Override
            public void executeStreaming(String c, Consumer<String> consumer, long timeoutSeconds) throws IOException {
                calls.add(c);
                super.executeStreaming(c, consumer, timeoutSeconds);
            }
        };
        cliFor().up(target(runner, "/ws", ContainerRuntime.PODMAN), UUID.randomUUID(), "my-fruit", line -> {});

        assertThat(calls).contains("command -v podman-compose");
        assertThat(calls).anyMatch(c -> c.startsWith("devcontainer up") && c.contains(" --docker-compose-path podman-compose"));
    }

    @Test
    void up_podman_withoutPodmanCompose_omitsComposePath() throws Exception {
        var calls = new ArrayList<String>();
        CommandRunner runner = new CannedRunner(List.of("{\"outcome\":\"success\",\"containerId\":\"abc123\"}"), 0) {
            @Override
            public String execute(String c) throws IOException {
                calls.add(c);
                throw new IOException("exit 1");
            }

            @Override
            public void executeStreaming(String c, Consumer<String> consumer, long timeoutSeconds) throws IOException {
                calls.add(c);
                super.executeStreaming(c, consumer, timeoutSeconds);
            }
        };
        cliFor().up(target(runner, "/ws", ContainerRuntime.PODMAN), UUID.randomUUID(), "my-fruit", line -> {});

        assertThat(calls).anyMatch(c -> c.startsWith("devcontainer up") && c.contains(" --docker-path podman"));
        assertThat(calls).noneMatch(c -> c.contains("--docker-compose-path"));
    }

    @Test
    void up_addsPlotIdLabel() throws Exception {
        var calls = new ArrayList<String>();
        cliFor().up(target(stubRunnerCapturing(calls), "/ws"), UUID.randomUUID(), "my-fruit", line -> {});

        assertThat(calls).anyMatch(c -> c.contains(" --id-label 'orchard.plot.id=" + PLOT_ID + "'"));
    }

    @Test
    void exec_identifiesTheFruitLikeUpAndDisablesTheUserEnvProbe() throws Exception {
        var calls = new ArrayList<String>();
        UUID fruitId = UUID.randomUUID();
        cliFor().exec(target(stubRunnerCapturing(calls), "/ws", ContainerRuntime.PODMAN), fruitId, "id -gn");

        assertThat(calls).singleElement().satisfies(c -> {
            assertThat(c).startsWith("devcontainer exec --workspace-folder '/ws' --docker-path podman");
            assertThat(c).contains(" --id-label 'orchard.fruit.id=" + fruitId + "'");
            assertThat(c).contains(" --id-label 'orchard.plot.id=" + PLOT_ID + "'");
            assertThat(c).contains(" --default-user-env-probe none ");
            assertThat(c).endsWith(" -- /bin/sh -c 'id -gn'");
        });
    }

    @Test
    void up_workspaceWithSpace_isQuoted() throws Exception {
        var calls = new ArrayList<String>();
        cliFor().up(target(stubRunnerCapturing(calls), "/tmp/a b/ws"), UUID.randomUUID(), "my-fruit", line -> {});

        assertThat(calls).anyMatch(c -> c.contains("--workspace-folder '/tmp/a b/ws' "));
    }

    @Test
    void inspectContainerName_usesRuntimeCli() throws Exception {
        var calls = new ArrayList<String>();
        cliFor().inspectContainerName(target(stubRunnerCapturing(calls), "/ws", ContainerRuntime.PODMAN), "abc123");

        assertThat(calls).singleElement().satisfies(c -> assertThat(c).startsWith("podman inspect 'abc123'"));
    }

    @Test
    void successOutcomeParsesContainerId() throws Exception {
        CannedRunner runner = new CannedRunner(List.of(
            "{\"type\":\"progress\",\"name\":\"Building image\"}",
            "{\"type\":\"progress\",\"name\":\"Installing features\"}",
            "{\"outcome\":\"success\",\"containerId\":\"abc123\",\"remoteUser\":\"vscode\",\"remoteWorkspaceFolder\":\"/workspace\"}"
        ), 0);

        DevcontainerCliResult result = cliFor().up(target(runner, "/workspace"), UUID.randomUUID(), "my-fruit", line -> {});

        assertThat(result.containerId()).isEqualTo("abc123");
        assertThat(result.remoteUser()).isEqualTo("vscode");
        assertThat(result.remoteWorkspaceFolder()).isEqualTo("/workspace");
    }

    @Test
    void errorOutcomeThrowsWithCliError() {
        CannedRunner runner = new CannedRunner(List.of(
            "{\"type\":\"progress\",\"name\":\"Building image\"}",
            "{\"outcome\":\"error\",\"message\":\"build failed\",\"description\":\"Dockerfile RUN exited 1\"}"
        ), 0);

        assertThatThrownBy(() -> cliFor().up(target(runner, "/workspace"), UUID.randomUUID(), "my-fruit", line -> {}))
            .isInstanceOf(DevcontainerCli.DevcontainerCliException.class)
            .satisfies(t -> {
                DevcontainerCli.DevcontainerCliException ex = (DevcontainerCli.DevcontainerCliException) t;
                assertThat(ex.error().description()).isEqualTo("Dockerfile RUN exited 1");
                assertThat(ex.error().message()).isEqualTo("build failed");
                assertThat(ex.getMessage()).isEqualTo("Dockerfile RUN exited 1");
            });
    }

    @Test
    void disallowedFeaturePopulatesId() {
        CannedRunner runner = new CannedRunner(List.of(
            "{\"outcome\":\"error\",\"disallowedFeatureId\":\"ghcr.io/devcontainers/features/java:1\",\"didStopContainer\":true,\"containerId\":\"xyz789\"}"
        ), 0);

        assertThatThrownBy(() -> cliFor().up(target(runner, "/workspace"), UUID.randomUUID(), "my-fruit", line -> {}))
            .isInstanceOf(DevcontainerCli.DevcontainerCliException.class)
            .satisfies(t -> {
                DevcontainerCli.DevcontainerCliException ex = (DevcontainerCli.DevcontainerCliException) t;
                assertThat(ex.error().disallowedFeatureId())
                    .isEqualTo("ghcr.io/devcontainers/features/java:1");
                assertThat(ex.error().didStopContainer()).isTrue();
                assertThat(ex.error().containerId()).isEqualTo("xyz789");
            });
    }

    @Test
    void noOutcomeLineThrowsCliCrashError() {
        CannedRunner runner = new CannedRunner(List.of(
            "{\"type\":\"progress\",\"name\":\"Building image\"}",
            "{\"type\":\"progress\",\"name\":\"Half-built\"}"
        ), 0);

        assertThatThrownBy(() -> cliFor().up(target(runner, "/workspace"), UUID.randomUUID(), "my-fruit", line -> {}))
            .isInstanceOf(DevcontainerCli.DevcontainerCliException.class)
            .satisfies(t -> {
                DevcontainerCli.DevcontainerCliException ex = (DevcontainerCli.DevcontainerCliException) t;
                assertThat(ex.error().message()).isEqualTo("no outcome line");
            });
    }

    @Test
    void rawLineConsumerSeesEveryLine() throws Exception {
        List<String> fed = List.of(
            "{\"type\":\"progress\",\"name\":\"Building image\"}",
            "{\"type\":\"progress\",\"name\":\"Installing features\"}",
            "{\"outcome\":\"success\",\"containerId\":\"abc123\",\"remoteUser\":\"vscode\",\"remoteWorkspaceFolder\":\"/workspace\"}"
        );
        CannedRunner runner = new CannedRunner(fed, 0);

        List<String> observed = new ArrayList<>();
        cliFor().up(target(runner, "/workspace"), UUID.randomUUID(), "my-fruit", observed::add);

        assertThat(observed).containsExactlyElementsOf(fed);
    }

    @Test
    void execTargetsTheSuppliedWorkspacePath() throws Exception {
        var calls = new ArrayList<String>();
        CommandRunner runner = stubRunnerCapturing(calls);
        var cli = new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 60, 60));

        cli.exec(target(runner, "/srv/custom-workspace"), PLOT_ID, "echo hi");

        assertThat(calls).anyMatch(c -> c.contains("--workspace-folder '/srv/custom-workspace'"));
    }

    @Test
    void exec_identifiesTheFruitByTheSameLabelsAsUp() throws Exception {
        var calls = new ArrayList<String>();
        var fruitId = UUID.randomUUID();
        var cli = new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 60, 60));

        cli.exec(target(stubRunnerCapturing(calls), "/workspace"), fruitId, "echo hi");

        assertThat(calls).singleElement().satisfies(c -> assertThat(c)
            .contains("--workspace-folder '/workspace'")
            .contains("--id-label 'orchard.fruit.id=" + fruitId + "'")
            .contains("--id-label '" + ContainerLabels.label(PLOT_ID) + "'"));
    }

    @Test
    void exec_returnsTheCommandStdout() throws Exception {
        CommandRunner runner = new CommandRunner() {
            @Override
            public String execute(String c) { throw new UnsupportedOperationException(); }

            @Override
            public String execute(String c, long timeoutSeconds) { return "from-the-fruit\n"; }

            @Override
            public java.util.Optional<String> readFile(String p) { return java.util.Optional.empty(); }

            @Override
            public void executeStreaming(String c, Consumer<String> consumer, long timeoutSeconds) {
                throw new UnsupportedOperationException();
            }
        };
        var cli = new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 60, 60));

        assertThat(cli.exec(target(runner, "/workspace"), PLOT_ID, "echo hi")).isEqualTo("from-the-fruit\n");
    }

    @Test
    void exec_commandIsQuotedForContainerShell() throws Exception {
        var calls = new ArrayList<String>();
        var cli = new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 60, 60));

        cli.exec(target(stubRunnerCapturing(calls), "/workspace"), PLOT_ID, "echo hi; touch /tmp/x");

        assertThat(calls).singleElement().satisfies(c ->
            assertThat(c).endsWith("-- /bin/sh -c 'echo hi; touch /tmp/x'"));
    }

    @Test
    void upTargetsTheSuppliedWorkspacePath() throws Exception {
        var calls = new ArrayList<String>();
        CommandRunner runner = stubRunnerCapturing(calls);
        var cli = new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 60, 60));

        cli.up(target(runner, "/srv/custom-workspace"), UUID.randomUUID(), "my-fruit", line -> {});

        assertThat(calls).anyMatch(c -> c.contains("--workspace-folder '/srv/custom-workspace'"));
    }

    @Test
    void runUserCommands_targetsExistingContainerWithoutPostAttach() throws Exception {
        var calls = new ArrayList<String>();
        CommandRunner runner = new CannedRunner(List.of(), 0) {
            @Override
            public String execute(String c, long timeoutSeconds) {
                calls.add(c);
                return "{\"outcome\":\"success\",\"result\":\"done\"}\n";
            }
        };

        cliFor().runUserCommands(target(runner, "/srv/ws"), "abc123");

        assertThat(calls).containsExactly(
            "devcontainer run-user-commands --workspace-folder '/srv/ws' --container-id 'abc123'"
                + " --log-format json --skip-post-attach");
    }

    @Test
    void runUserCommands_errorOutcome_throws() {
        CommandRunner runner = new CannedRunner(List.of(), 0) {
            @Override
            public String execute(String c, long timeoutSeconds) {
                return "{\"outcome\":\"error\",\"message\":\"postStartCommand failed\"}\n";
            }
        };

        assertThatThrownBy(() -> cliFor().runUserCommands(target(runner, "/srv/ws"), "abc123"))
            .isInstanceOf(DevcontainerCli.DevcontainerCliException.class)
            .hasMessageContaining("postStartCommand failed");
    }
    @Test
    void runUserCommands_noOutcomeLine_throws() {
        CommandRunner runner = new CannedRunner(List.of(), 0) {
            @Override
            public String execute(String c, long timeoutSeconds) {
                return "{\"type\":\"progress\",\"name\":\"Running postStartCommand\"}\n";
            }
        };

        assertThatThrownBy(() -> cliFor().runUserCommands(target(runner, "/srv/ws"), "abc123"))
            .isInstanceOf(DevcontainerCli.DevcontainerCliException.class)
            .satisfies(t -> {
                DevcontainerCli.DevcontainerCliException ex = (DevcontainerCli.DevcontainerCliException) t;
                assertThat(ex.error().message()).isEqualTo("no outcome line");
                assertThat(ex.error().containerId()).isEqualTo("abc123");
            });
    }

    @Test
    void runUserCommands_errorOutcomeWithoutContainerId_fillsInTargetContainer() {
        CommandRunner runner = new CannedRunner(List.of(), 0) {
            @Override
            public String execute(String c, long timeoutSeconds) {
                return "{\"outcome\":\"error\",\"message\":\"m\",\"description\":\"d\"}\n";
            }
        };

        assertThatThrownBy(() -> cliFor().runUserCommands(target(runner, "/srv/ws"), "abc123"))
            .isInstanceOf(DevcontainerCli.DevcontainerCliException.class)
            .satisfies(t -> {
                CliError error = ((DevcontainerCli.DevcontainerCliException) t).error();
                assertThat(error.containerId()).isEqualTo("abc123");
                assertThat(error.description()).isEqualTo("d");
            });
    }

    /** Holds one devcontainer.json and records commands and stdin payloads. */
    static final class ConfigRunner implements CommandRunner {
        final List<String> calls = new ArrayList<>();
        final Map<String, String> written = new LinkedHashMap<>();
        private final String config;
        String composeConfig = "{\"services\":{\"app\":{}}}";

        boolean tempDirectoryWorks = true;

        ConfigRunner(String config) { this.config = config; }

        @Override
        public String execute(String c) { return execute(c, 0L); }

        @Override
        public String execute(String c, long timeoutSeconds) {
            calls.add(c);
            if (c.startsWith("mktemp")) {
                return tempDirectoryWorks ? "/tmp/orchard-x\n" : "";
            }
            return c.contains(" config --format json") ? composeConfig : "";
        }

        @Override
        public String execute(String c, byte[] stdin, long timeoutSeconds) {
            calls.add(c);
            written.put(c, new String(stdin, StandardCharsets.UTF_8));
            return "";
        }

        @Override
        public java.util.Optional<String> readFile(String p) {
            return config != null && p.endsWith("/.devcontainer/devcontainer.json")
                ? java.util.Optional.of(config) : java.util.Optional.empty();
        }

        @Override
        public void executeStreaming(String c, Consumer<String> consumer, long timeoutSeconds) {
            calls.add(c);
            consumer.accept("{\"outcome\":\"success\",\"containerId\":\"abc123\"}");
        }

        String upCommand() {
            return calls.stream().filter(c -> c.startsWith("devcontainer up")).findFirst().orElseThrow();
        }
    }

    private static void up(ConfigRunner runner, ContainerRuntime runtime, boolean gatewayAlias) throws Exception {
        cliFor().up(new ExecTarget(runner, "/ws", PLOT_ID, runtime, gatewayAlias),
            UUID.randomUUID(), "my-fruit", line -> {});
    }

    private static final String IMAGE_CONFIG = """
        {
          // the repo's own run args must survive the merge
          "image": "ubuntu",
          "runArgs": ["--label", "x=y"],
        }
        """;

    @Test
    void up_withGatewayAlias_onDocker_passesAFullCopyOverrideConfig() throws Exception {
        var runner = new ConfigRunner(IMAGE_CONFIG);

        up(runner, ContainerRuntime.DOCKER, true);

        assertThat(runner.upCommand())
            .contains(" --override-config '/tmp/orchard-x/devcontainer.json'")
            .doesNotContain(" --config ");
        assertThat(runner.written.values()).singleElement().satisfies(override -> assertThat(override)
            .contains("\"--add-host\",\"host.docker.internal:host-gateway\"")
            .contains("\"--label\"")
            .contains("\"ubuntu\""));
        // Nothing is written into the checkout, and the temp directory is removed.
        assertThat(runner.written.keySet()).noneMatch(c -> c.contains("/ws/"));
        assertThat(runner.calls).contains("rm -rf '/tmp/orchard-x'");
    }

    @Test
    void up_withoutGatewayAlias_runsExactlyTheSameCommandsAsBefore() throws Exception {
        var runner = new ConfigRunner(IMAGE_CONFIG);

        up(runner, ContainerRuntime.DOCKER, false);

        assertThat(runner.calls).singleElement().satisfies(c -> assertThat(c)
            .startsWith("devcontainer up")
            .doesNotContain("--override-config")
            .doesNotContain("--config "));
    }

    @Test
    void up_withGatewayAlias_onPodman_needsNoOverride() throws Exception {
        var runner = new ConfigRunner(IMAGE_CONFIG);

        up(runner, ContainerRuntime.PODMAN, true);

        assertThat(runner.upCommand()).doesNotContain("--override-config");
        assertThat(runner.written).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"--network=container:db\"",
        "\"--net=container:db\"",
        "\"--network\", \"container:db\"",
        "\"--net\", \"container:db\""})
    void up_withGatewayAlias_joiningAContainersNetwork_leavesTheAliasOutAndWarns(String network) throws Exception {
        var runner = new ConfigRunner("{\"image\": \"ubuntu\", \"runArgs\": [" + network + "]}");
        var log = new ByteArrayOutputStream();
        PrintStream stderr = System.err;
        System.setErr(new PrintStream(log, true, StandardCharsets.UTF_8));
        try {
            up(runner, ContainerRuntime.DOCKER, true);
        } finally {
            System.setErr(stderr);
        }

        // slf4j-simple, the nursery tests' binding, writes to whatever System.err is now.
        assertThat(log.toString(StandardCharsets.UTF_8)).contains("WARN").contains("not adding the gateway host");
        assertThat(runner.upCommand()).doesNotContain("--override-config");
        assertThat(runner.written).isEmpty();
        assertThat(runner.calls).contains("rm -rf '/tmp/orchard-x'");
    }

    @Test
    void up_withGatewayAlias_onAnOrdinaryNetwork_stillAddsTheAlias() throws Exception {
        var runner = new ConfigRunner("""
            {"image": "ubuntu", "runArgs": ["--network", "host", "--label", "container:x"]}
            """);

        up(runner, ContainerRuntime.DOCKER, true);

        assertThat(runner.upCommand()).contains("--override-config");
    }

    @Test
    void up_compose_addsAnExtraHostsFileForTheService() throws Exception {
        var runner = new ConfigRunner("""
            {"dockerComposeFile": "compose.yml", "service": "app"}
            """);

        up(runner, ContainerRuntime.DOCKER, true);

        assertThat(runner.calls).contains(
            "docker compose -f '/ws/.devcontainer/compose.yml' config --format json");
        assertThat(runner.written).containsEntry("cat > '/tmp/orchard-x/compose.yml'",
            "{\"services\":{\"app\":{\"extra_hosts\":[\"host.docker.internal:host-gateway\"]}}}");
        assertThat(runner.written.get("cat > '/tmp/orchard-x/devcontainer.json'"))
            .contains("\"dockerComposeFile\":[\"compose.yml\",\"/tmp/orchard-x/compose.yml\"]")
            .doesNotContain("runArgs");
        assertThat(runner.upCommand()).contains(" --override-config '/tmp/orchard-x/devcontainer.json'");
    }

    @Test
    void up_compose_putsTheAliasOnTheServiceThatOwnsTheNetwork() throws Exception {
        var runner = new ConfigRunner("""
            {"dockerComposeFile": ["compose.yml"], "service": "app"}
            """);
        runner.composeConfig = "{\"services\":{\"app\":{\"network_mode\":\"service:db\"},\"db\":{}}}";

        up(runner, ContainerRuntime.DOCKER, true);

        assertThat(runner.written.get("cat > '/tmp/orchard-x/compose.yml'")).startsWith("{\"services\":{\"db\":");
    }

    private static void assertRefusedForTheGatewayAlias(ConfigRunner runner) {
        assertThatThrownBy(() -> up(runner, ContainerRuntime.DOCKER, true))
            .isInstanceOf(DevcontainerCli.DevcontainerCliException.class)
            .hasMessageContaining("host.docker.internal:host-gateway");
        assertThat(runner.calls).noneMatch(c -> c.startsWith("devcontainer up"));
    }

    @Test
    void up_withGatewayAlias_andNoTempDirectory_fails() {
        var runner = new ConfigRunner(IMAGE_CONFIG);
        runner.tempDirectoryWorks = false;

        assertRefusedForTheGatewayAlias(runner);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{not json",
        "[]",
        "{\"image\": \"ubuntu\", \"runArgs\": \"--init\"}",
        "{\"dockerComposeFile\": \"compose.yml\"}",
        "{\"dockerComposeFile\": [], \"service\": \"app\"}"})
    void up_withGatewayAlias_andAConfigItCannotMerge_fails(String config) {
        var runner = new ConfigRunner(config);

        assertRefusedForTheGatewayAlias(runner);
    }

    @Test
    void up_withGatewayAlias_andNoReadableConfig_fails() {
        assertRefusedForTheGatewayAlias(new ConfigRunner(null));
    }

    @Test
    void up_compose_joiningAContainerOutsideTheProject_leavesTheAliasOut() throws Exception {
        var runner = new ConfigRunner("""
            {"dockerComposeFile": "compose.yml", "service": "app"}
            """);
        runner.composeConfig = "{\"services\":{\"app\":{\"network_mode\":\"container:db\"}}}";

        up(runner, ContainerRuntime.DOCKER, true);

        assertThat(runner.upCommand()).doesNotContain("--override-config");
    }

    @Test
    void outcomeLinesWithUnknownFieldsStillBind() throws Exception {
        CannedRunner runner = new CannedRunner(List.of(
            "{\"outcome\":\"success\",\"containerId\":\"abc123\",\"remoteUser\":\"vscode\","
                + "\"remoteWorkspaceFolder\":\"/workspace\",\"addedInSomeLaterCli\":{\"x\":1}}"
        ), 0);

        DevcontainerCliResult result = cliFor().up(target(runner, "/workspace"), UUID.randomUUID(), "my-fruit", line -> {});

        assertThat(result).isEqualTo(new DevcontainerCliResult("abc123", null, "vscode", "/workspace"));
    }
}
