package dev.orchard.nursery;

import dev.orchard.core.model.DevfileSeed;
import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.FruitState;
import dev.orchard.core.model.LifecycleCommand;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.Seed;
import dev.orchard.core.model.VmPlot;
import dev.orchard.core.model.VmSpec;
import dev.orchard.core.model.WaitFor;
import dev.orchard.nursery.event.FruitProgressEvent;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ExecTarget;
import dev.orchard.vine.SshVine;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.util.List;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link FruitGrower}.
 *
 * <p>The CLI path is tested by mocking {@link DevcontainerCli} directly. The legacy docker path
 * is tested via the feature flag — its behaviour mirrors the pre-#74 grow flow and is exercised
 * end-to-end by {@code FruitGrowerIT}; we only assert here that the legacy code path is taken
 * when the flag is off (CLI mock is never invoked) and that the {@code parsePortOutput} helpers
 * still round-trip correctly.
 */
class FruitGrowerTest {

    private static final UUID GROVE_ID = UUID.randomUUID();
    private static final UUID SEEDLING_ID = UUID.randomUUID();
    private static final String WORKSPACE_PATH = "/workspace";


    @Test
    void parsePortOutput_standardTcpMapping() {
        List<Fruit.PortMapping> mappings = FruitGrower.parsePortOutput("8080/tcp -> 0.0.0.0:8080");

        assertThat(mappings).containsExactly(new Fruit.PortMapping(8080, 8080, "tcp"));
    }

    @Test
    void parsePortOutput_multipleMappings() {
        String output = "8080/tcp -> 0.0.0.0:8080\n3000/tcp -> 0.0.0.0:3000";

        List<Fruit.PortMapping> mappings = FruitGrower.parsePortOutput(output);

        assertThat(mappings).hasSize(2);
        assertThat(mappings.get(0)).isEqualTo(new Fruit.PortMapping(8080, 8080, "tcp"));
        assertThat(mappings.get(1)).isEqualTo(new Fruit.PortMapping(3000, 3000, "tcp"));
    }

    @Test
    void parsePortOutput_skipsIpv6Lines() {
        String output = "8080/tcp -> 0.0.0.0:8080\n8080/tcp -> [::]:8080";

        List<Fruit.PortMapping> mappings = FruitGrower.parsePortOutput(output);

        assertThat(mappings).hasSize(1);
        assertThat(mappings.getFirst()).isEqualTo(new Fruit.PortMapping(8080, 8080, "tcp"));
    }

    @Test
    void parsePortOutput_differentHostPort() {
        List<Fruit.PortMapping> mappings = FruitGrower.parsePortOutput("8080/tcp -> 0.0.0.0:49152");

        assertThat(mappings).containsExactly(new Fruit.PortMapping(8080, 49152, "tcp"));
    }

    @Test
    void parsePortOutput_emptyOutput() {
        List<Fruit.PortMapping> mappings = FruitGrower.parsePortOutput("");
        assertThat(mappings).isEmpty();
    }

    @Test
    void parsePortOutput_noArrowOutput() {
        List<Fruit.PortMapping> mappings = FruitGrower.parsePortOutput("no ports");
        assertThat(mappings).isEmpty();
    }

    @Test
    void parsePortOutput_udpProtocol() {
        List<Fruit.PortMapping> mappings = FruitGrower.parsePortOutput("53/udp -> 0.0.0.0:53");

        assertThat(mappings).containsExactly(new Fruit.PortMapping(53, 53, "udp"));
    }


    @Test
    void growViaCli_happyPath_returnsRipeFruit() throws Exception {
        DevcontainerCli cli = mock(DevcontainerCli.class);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        CommandRunner runner = runner();
        Fruit fruit = buddedFruit(defaultSeed());

        when(cli.up(atWorkspace(WORKSPACE_PATH), eq(fruit.id()), eq(fruit.containerName()), any()))
            .thenReturn(new DevcontainerCliResult("c123", null, "vscode", WORKSPACE_PATH));
        when(cli.inspectContainerName(any(), eq("c123"))).thenReturn("real-container-name");

        FruitGrower grower = new FruitGrower(cli, true, events);

        Fruit result = grower.grow(execTarget(runner), fruit).get();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        assertThat(result.containerId()).isEqualTo("c123");
        assertThat(result.containerName()).isEqualTo("real-container-name");
    }

    @Test
    void growViaCli_capturesComposeProjectName() throws Exception {
        DevcontainerCli cli = mock(DevcontainerCli.class);
        CommandRunner runner = runner();
        Fruit withProject = buddedFruit(defaultSeed());
        Fruit withoutProject = buddedFruit(defaultSeed());

        when(cli.up(atWorkspace(WORKSPACE_PATH), eq(withProject.id()), any(), any()))
            .thenReturn(new DevcontainerCliResult("c1", "proj", "vscode", WORKSPACE_PATH));
        when(cli.up(atWorkspace(WORKSPACE_PATH), eq(withoutProject.id()), any(), any()))
            .thenReturn(new DevcontainerCliResult("c2", null, "vscode", WORKSPACE_PATH));
        when(cli.inspectContainerName(any(), any())).thenReturn("real-name");

        FruitGrower grower = new FruitGrower(cli, true, mock(ApplicationEventPublisher.class));

        assertThat(grower.grow(execTarget(runner), withProject).get().composeProjectName()).isEqualTo("proj");
        assertThat(grower.grow(execTarget(runner), withoutProject).get().composeProjectName()).isNull();
    }

    @Test
    void growViaCli_cliError_returnsRottedFruit() throws Exception {
        DevcontainerCli cli = mock(DevcontainerCli.class);
        CommandRunner runner = runner();
        Fruit fruit = buddedFruit(defaultSeed());

        CliError error = new CliError("boom", "feature install failed", "ghcr.io/devcontainers/features/bad:1",
            null, false, "https://example/docs");
        doThrow(new DevcontainerCli.DevcontainerCliException(error))
            .when(cli).up(any(), any(), anyString(), any());

        FruitGrower grower = new FruitGrower(cli, true, null);

        Fruit result = grower.grow(execTarget(runner), fruit).get();

        assertThat(result.state()).isEqualTo(FruitState.ROTTED);
        // Inspect should not be called once the up() throws.
        verify(cli, never()).inspectContainerName(any(), anyString());
    }

    @Test
    void growViaCli_postAttachWaitFor_staysBuddedUntilAttach() throws Exception {
        DevcontainerCli cli = mock(DevcontainerCli.class);
        CommandRunner runner = runner();
        Seed seed = Seed.devcontainer()
            .name("post-attach-seed")
            .image("mcr.microsoft.com/devcontainers/base:ubuntu")
            .waitFor(WaitFor.POST_ATTACH_COMMAND)
            .postAttachCommand(new LifecycleCommand.Sequential(List.of("echo", "hi")))
            .build();
        Fruit fruit = buddedFruit(seed);

        when(cli.up(atWorkspace(WORKSPACE_PATH), eq(fruit.id()), eq(fruit.containerName()), any()))
            .thenReturn(new DevcontainerCliResult("c-pa", null, "vscode", WORKSPACE_PATH));
        when(cli.inspectContainerName(any(), eq("c-pa"))).thenReturn(fruit.containerName());

        FruitGrower grower = new FruitGrower(cli, true, null);

        // grow() must NOT flip to RIPE when waitFor=POST_ATTACH_COMMAND.
        Fruit afterGrow = grower.grow(execTarget(runner), fruit).get();
        assertThat(afterGrow.state()).isEqualTo(FruitState.BUDDING);
        assertThat(afterGrow.containerId()).isEqualTo("c-pa");

        // attach() runs the post-attach command via CLI exec and flips to RIPE.
        Fruit afterAttach = grower.attach(execTarget(runner), afterGrow).get();
        verify(cli).exec(atWorkspace(WORKSPACE_PATH), any(UUID.class), eq("echo hi"));
        assertThat(afterAttach.state()).isEqualTo(FruitState.RIPE);
    }

    @Test
    void growViaCli_publishesPhaseTransitionEvents() throws Exception {
        DevcontainerCli cli = mock(DevcontainerCli.class);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        CommandRunner runner = runner();
        Fruit fruit = buddedFruit(defaultSeed());

        // Simulate the CLI streaming three JSON lines: a build start, a feature install, and
        // the terminal outcome=success. The grower's PhaseTransitionFilter should publish on
        // each distinct phase boundary.
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<String> sink = inv.getArgument(3);
            sink.accept("{\"type\":\"progress\",\"message\":\"Building image abc\"}");
            sink.accept("{\"type\":\"progress\",\"message\":\"Running install.sh for ghcr.io/.../node:1\"}");
            sink.accept("{\"outcome\":\"success\",\"containerId\":\"c-events\"}");
            return new DevcontainerCliResult("c-events", null, "vscode", WORKSPACE_PATH);
        }).when(cli).up(any(), any(), anyString(), any());

        when(cli.inspectContainerName(any(), eq("c-events"))).thenReturn(fruit.containerName());

        FruitGrower grower = new FruitGrower(cli, true, events);

        Fruit result = grower.grow(execTarget(runner), fruit).get();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(events, atLeastOnce()).publishEvent(captor.capture());
        List<FruitProgressEvent> published = captor.getAllValues().stream()
            .filter(FruitProgressEvent.class::isInstance)
            .map(FruitProgressEvent.class::cast)
            .toList();
        assertThat(published).isNotEmpty();
        assertThat(published).extracting(FruitProgressEvent::phase)
            .containsExactly("BUILD_START", "FEATURE_INSTALL_START", "READY");
        assertThat(published.getFirst().fruitId()).isEqualTo(fruit.id());
        assertThat(published.getFirst().groveId()).isEqualTo(fruit.groveId());
    }

    @Test
    void growExecutesAgainstTheSuppliedWorkspacePath() throws Exception {
        // Regression coverage for the FruitGrower/CommandRunner decoupling (#86): the CLI must
        // receive whatever workspace path grow() was called with, not a hardcoded "/workspace".
        DevcontainerCli cli = mock(DevcontainerCli.class);
        CommandRunner runner = runner();
        Fruit fruit = buddedFruit(defaultSeed());
        String customWorkspacePath = "/custom/workspace";

        when(cli.up(atWorkspace(customWorkspacePath), eq(fruit.id()), eq(fruit.containerName()), any()))
            .thenReturn(new DevcontainerCliResult("c-custom", null, "vscode", customWorkspacePath));
        when(cli.inspectContainerName(any(), eq("c-custom"))).thenReturn(fruit.containerName());

        FruitGrower grower = new FruitGrower(cli, true, null);

        Fruit result = grower.grow(new ExecTarget(runner, customWorkspacePath, SEEDLING_ID, ContainerRuntime.DOCKER), fruit).get();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        verify(cli).up(atWorkspace(customWorkspacePath), eq(fruit.id()), eq(fruit.containerName()), any());
        verify(cli, never()).up(atWorkspace(WORKSPACE_PATH), any(), anyString(), any());
    }

    @Test
    void growViaDocker_featureFlagOff_usesLegacyPath() throws Exception {
        DevcontainerCli cli = mock(DevcontainerCli.class);
        CommandRunner runner = runner();
        Fruit fruit = buddedFruit(defaultSeed());

        // Feature flag off — even though a CLI mock is wired, grow() must route to the legacy
        // path. We can't run docker over SSH from a unit test, so the runner's bogus target makes
        // executeSsh() fail; the grower's catch-all maps that to ROTTED. The critical assertion
        // is that the CLI mock was never touched.
        FruitGrower grower = new FruitGrower(cli, false, null);

        Fruit result = grower.grow(execTarget(runner), fruit).get();

        verify(cli, never()).up(any(), any(), anyString(), any());
        verify(cli, never()).inspectContainerName(any(), anyString());
        // The legacy path's SSH call will fail (no real VM), so the fruit rots — that's the
        // signal we took the legacy branch.
        assertThat(result.state()).isEqualTo(FruitState.ROTTED);
    }

    @Test
    void containerNameRegression_isPreservedAfterGrow() throws Exception {
        // Regression: the CLI may name the actual container
        // differently from Fruit.containerName (e.g. on regrow). FruitGrower MUST call
        // inspectContainerName and overwrite Fruit.containerName with the real value.
        DevcontainerCli cli = mock(DevcontainerCli.class);
        CommandRunner runner = runner();
        Fruit fruit = buddedFruit(defaultSeed());
        String originalContainerName = fruit.containerName();

        when(cli.up(atWorkspace(WORKSPACE_PATH), eq(fruit.id()), eq(fruit.containerName()), any()))
            .thenReturn(new DevcontainerCliResult("c-real", null, "vscode", WORKSPACE_PATH));
        when(cli.inspectContainerName(any(), eq("c-real"))).thenReturn("real-container-name");

        FruitGrower grower = new FruitGrower(cli, true, null);

        Fruit result = grower.grow(execTarget(runner), fruit).get();

        assertThat(result.containerName())
            .as("Fruit.containerName must reflect the actual host name returned by docker inspect")
            .isEqualTo("real-container-name")
            .isNotEqualTo(originalContainerName);
        assertThat(result.containerId()).isEqualTo("c-real");
        verify(cli).inspectContainerName(argThat(t -> t.runner() == runner), eq("c-real"));
    }


    private static final LifecycleCommand POST_START = new LifecycleCommand.Sequential(List.of("echo", "up"));

    private static FruitGrower plainGrower() {
        return new FruitGrower(mock(DevcontainerCli.class), false, mock(ApplicationEventPublisher.class));
    }

    private static Fruit runningFruit(Seed seed) {
        return buddedFruit(seed).withContainerDetails("cid1", List.of());
    }

    private static Seed seedWithPostStart() {
        return Seed.devcontainer()
            .name("orchard-fruit")
            .image("img")
            .postStartCommand(POST_START)
            .build();
    }

    @Test
    void pick_singleContainer_runsDockerStop() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);

        Fruit result = plainGrower().pick(execTarget(runner), runningFruit(defaultSeed())).join();

        assertThat(result.state()).isEqualTo(FruitState.PICKED);
        verify(runner).execute("docker stop 'cid1'");
    }

    private static final String PROJECT_FILTER = "'label=com.docker.compose.project=proj'";

    @Test
    void pick_compose_stopsEveryProjectContainerByLabel() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(eq("docker ps -aq --filter " + PROJECT_FILTER), anyLong())).thenReturn("c1\nc2\n");
        Fruit fruit = runningFruit(defaultSeed()).withComposeProjectName("proj");

        Fruit result = plainGrower().pick(execTarget(runner), fruit).join();

        assertThat(result.state()).isEqualTo(FruitState.PICKED);
        verify(runner).execute(eq("docker stop 'c1' 'c2'"), anyLong());
        verify(runner, never()).execute(contains(" compose "));
        verify(runner, never()).execute(contains(" compose "), anyLong());
    }

    @Test
    void pick_compose_noContainers_isPicked() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(anyString(), anyLong())).thenReturn("");
        Fruit fruit = runningFruit(defaultSeed()).withComposeProjectName("proj");

        assertThat(plainGrower().pick(execTarget(runner), fruit).join().state()).isEqualTo(FruitState.PICKED);
        verify(runner, never()).execute(startsWith("docker stop"), anyLong());
    }

    @Test
    void compost_composeFruit_removesProjectContainersNetworksAndVolumesByLabel() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        String filter = "'label=com.docker.compose.project=my proj'";
        when(runner.execute(anyString(), anyLong())).thenReturn("");
        when(runner.execute(eq("podman ps -aq --filter " + filter), anyLong())).thenReturn("c1\nc2\n");
        when(runner.execute(eq("podman network ls -q --filter " + filter), anyLong())).thenReturn("n1\n");
        when(runner.execute(eq("podman volume ls -q --filter " + filter), anyLong())).thenReturn("v1\n");
        Fruit fruit = runningFruit(defaultSeed()).withComposeProjectName("my proj");

        plainGrower().compost(target(runner, "/h/ws", ContainerRuntime.PODMAN), fruit).join();

        var order = inOrder(runner);
        order.verify(runner).execute(eq("podman rm -f 'c1' 'c2'"), anyLong());
        order.verify(runner).execute(eq("podman network rm 'n1'"), anyLong());
        order.verify(runner).execute(eq("podman volume rm -f 'v1'"), anyLong());
        verify(runner, never()).execute(contains(" compose "));
        verify(runner, never()).execute(contains(" compose "), anyLong());
    }

    @Test
    void compost_singleContainer_removesOnlyThatContainer() throws Exception {
        var runner = new RecordingRunner();

        plainGrower().compost(target(runner, "/h/ws", ContainerRuntime.DOCKER), runningFruit(defaultSeed())).join();

        assertThat(runner.commands).containsExactly("docker rm -f 'cid1'");
    }

    @Test
    void pick_commandFails_completesExceptionally() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(anyString())).thenThrow(new IOException("boom"));

        assertThatThrownBy(() -> plainGrower().pick(execTarget(runner), runningFruit(defaultSeed())).join())
            .isInstanceOf(CompletionException.class);
    }

    @Test
    void ripen_singleContainer_runsDockerStart_thenPostStart() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);

        Fruit result = plainGrower().ripen(execTarget(runner), runningFruit(seedWithPostStart())).join();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        var order = inOrder(runner);
        order.verify(runner).execute("docker start 'cid1'");
        order.verify(runner).execute("'docker' 'exec' 'cid1' '/bin/sh' '-c' 'echo up'");
        order.verifyNoMoreInteractions();
    }

    @Test
    void ripen_devfileSeed_runsPostStart() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        Seed seed = DevfileSeed.builder().name("n").image("img").postStartCommand(POST_START).build();

        Fruit result = plainGrower().ripen(execTarget(runner), runningFruit(seed)).join();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        var order = inOrder(runner);
        order.verify(runner).execute("docker start 'cid1'");
        order.verify(runner).execute("'docker' 'exec' 'cid1' '/bin/sh' '-c' 'echo up'");
        order.verifyNoMoreInteractions();
    }

    @Test
    void ripen_compose_startsEveryProjectContainerByLabel() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(eq("docker ps -aq --filter " + PROJECT_FILTER), anyLong())).thenReturn("c1\nc2\n");
        Fruit fruit = runningFruit(seedWithPostStart()).withComposeProjectName("proj");

        Fruit result = plainGrower().ripen(execTarget(runner), fruit).join();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        var order = inOrder(runner);
        order.verify(runner).execute(eq("docker ps -aq --filter " + PROJECT_FILTER), anyLong());
        order.verify(runner).execute(eq("docker start 'c1' 'c2'"), anyLong());
        order.verify(runner).execute("'docker' 'exec' 'cid1' '/bin/sh' '-c' 'echo up'");
        order.verifyNoMoreInteractions();
    }

    @Test
    void ripen_compose_retriesStartUntilNamespaceDependentsStart() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(eq("docker ps -aq --filter " + PROJECT_FILTER), anyLong())).thenReturn("app\ndb\n");
        when(runner.execute(eq("docker start 'app' 'db'"), anyLong()))
            .thenThrow(new IOException("cannot join network of a non running container"))
            .thenReturn("");
        Fruit fruit = runningFruit(defaultSeed()).withComposeProjectName("proj");

        assertThat(plainGrower().ripen(execTarget(runner), fruit).join().state()).isEqualTo(FruitState.RIPE);
        verify(runner, times(2)).execute(eq("docker start 'app' 'db'"), anyLong());
    }

    @Test
    void ripen_compose_startKeepsFailing_completesExceptionallyAfterOnePassPerContainer() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(eq("docker ps -aq --filter " + PROJECT_FILTER), anyLong())).thenReturn("a\nb\nc\n");
        when(runner.execute(startsWith("docker start"), anyLong())).thenThrow(new IOException("boom"));
        Fruit fruit = runningFruit(defaultSeed()).withComposeProjectName("proj");

        assertThatThrownBy(() -> plainGrower().ripen(execTarget(runner), fruit).join())
            .isInstanceOf(CompletionException.class);
        verify(runner, times(3)).execute(startsWith("docker start"), anyLong());
    }

    @Test
    void ripen_compose_noContainers_completesExceptionally() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(anyString(), anyLong())).thenReturn("");
        Fruit fruit = runningFruit(defaultSeed()).withComposeProjectName("proj");

        assertThatThrownBy(() -> plainGrower().ripen(execTarget(runner), fruit).join())
            .isInstanceOf(CompletionException.class)
            .hasMessageContaining("compose project proj has no containers");
    }

    @Test
    void ripen_noPostStart_runsOnlyStart() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);

        plainGrower().ripen(execTarget(runner), runningFruit(defaultSeed())).join();

        verify(runner).execute("docker start 'cid1'");
        org.mockito.Mockito.verifyNoMoreInteractions(runner);
    }

    @Test
    void ripen_startOk_postStartFails_stillRipe_logsWarning() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute("'docker' 'exec' 'cid1' '/bin/sh' '-c' 'echo up'")).thenThrow(new IOException("exit 128"));
        Fruit fruit = runningFruit(seedWithPostStart());

        java.io.PrintStream originalErr = System.err;
        var captured = new java.io.ByteArrayOutputStream();
        Fruit result;
        try {
            System.setErr(new java.io.PrintStream(captured, true));
            result = plainGrower().ripen(execTarget(runner), fruit).join();
        } finally {
            System.setErr(originalErr);
        }

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        verify(runner).execute("docker start 'cid1'");
        assertThat(captured.toString())
            .contains("WARN")
            .contains("postStartCommand")
            .contains(fruit.id().toString());
    }

    @Test
    void ripen_containerStartFails_completesExceptionally_withoutPostStart() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute("docker start 'cid1'")).thenThrow(new IOException("no such container"));

        assertThatThrownBy(() -> plainGrower().ripen(execTarget(runner), runningFruit(seedWithPostStart())).join())
            .isInstanceOf(CompletionException.class);
        verify(runner, never()).execute("'docker' 'exec' 'cid1' '/bin/sh' '-c' 'echo up'");
    }

    @Test
    void ripen_cliGrownDevcontainer_runsUserCommandsViaCli() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(org.mockito.ArgumentMatchers.startsWith("devcontainer run-user-commands"),
                org.mockito.ArgumentMatchers.anyLong()))
            .thenReturn("{\"outcome\":\"success\"}\n");
        FruitGrower grower = new FruitGrower(
            new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 600, 60)), true, null);

        Fruit result = grower.ripen(execTarget(runner), runningFruit(seedWithPostStart())).join();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        var order = inOrder(runner);
        order.verify(runner).execute("docker start 'cid1'");
        order.verify(runner).execute(
            "devcontainer run-user-commands --workspace-folder '" + WORKSPACE_PATH + "'"
                + " --container-id 'cid1' --log-format json --skip-post-attach",
            600L);
        order.verifyNoMoreInteractions();
    }

    @Test
    void ripen_cliGrownDevcontainer_userCommandsFail_stillRipe() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(org.mockito.ArgumentMatchers.startsWith("devcontainer run-user-commands"),
                org.mockito.ArgumentMatchers.anyLong()))
            .thenThrow(new IOException("exit 1"));
        FruitGrower grower = new FruitGrower(
            new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 600, 60)), true, null);

        Fruit result = grower.ripen(execTarget(runner), runningFruit(seedWithPostStart())).join();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
    }

    @Test
    void ripen_cliGrownDevcontainer_noOutcomeLine_stillRipe_logsWarning() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(org.mockito.ArgumentMatchers.startsWith("devcontainer run-user-commands"),
                org.mockito.ArgumentMatchers.anyLong()))
            .thenReturn("");
        FruitGrower grower = new FruitGrower(
            new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 600, 60)), true, null);
        Fruit fruit = runningFruit(seedWithPostStart());

        java.io.PrintStream originalErr = System.err;
        var captured = new java.io.ByteArrayOutputStream();
        Fruit result;
        try {
            System.setErr(new java.io.PrintStream(captured, true));
            result = grower.ripen(execTarget(runner), fruit).join();
        } finally {
            System.setErr(originalErr);
        }

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        assertThat(captured.toString())
            .contains("WARN")
            .contains("postStartCommand")
            .contains(fruit.id().toString())
            .contains("no result JSON");
    }

    @Test
    void ripen_devfileSeed_cliEnabled_stillRunsPostStartViaDockerExec() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        DevcontainerCli cli = mock(DevcontainerCli.class);
        Seed seed = DevfileSeed.builder().name("n").image("img").postStartCommand(POST_START).build();

        Fruit result = new FruitGrower(cli, true, null).ripen(execTarget(runner), runningFruit(seed)).join();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        var order = inOrder(runner);
        order.verify(runner).execute("docker start 'cid1'");
        order.verify(runner).execute("'docker' 'exec' 'cid1' '/bin/sh' '-c' 'echo up'");
        order.verifyNoMoreInteractions();
        org.mockito.Mockito.verifyNoInteractions(cli);
    }

    @Test
    void ripen_commandFails_completesExceptionally() throws Exception {
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(anyString())).thenThrow(new IOException("boom"));

        assertThatThrownBy(() -> plainGrower().ripen(execTarget(runner), runningFruit(defaultSeed())).join())
            .isInstanceOf(CompletionException.class);
    }


    private static Seed defaultSeed() {
        return Seed.devcontainer()
            .name("orchard-fruit")
            .image("mcr.microsoft.com/devcontainers/base:ubuntu")
            .build();
    }

    private static Fruit buddedFruit(Seed seed) {
        return Fruit.bud(GROVE_ID, SEEDLING_ID, seed);
    }

    private static CommandRunner runner() {
        // 127.0.0.255 / port 1 — guaranteed to refuse on any host the test runs on.
        return new SshVine(new VmPlot(SEEDLING_ID, UUID.randomUUID(), UUID.randomUUID(), null, PlotState.ROOTED, Instant.now(), null, "127.0.0.255", 1, List.of(), VmSpec.small()), java.nio.file.Path.of("/tmp/orchard-test/key")).commands();
    }

    /** Records every command and answers just enough for each grow path to run to completion. */
    private static final class RecordingRunner implements CommandRunner {
        final List<String> commands = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile String psService = "web";

        @Override
        public String execute(String c) {
            commands.add(c);
            return c.contains(" ps --format") ? "cid1|" + psService + "|n\n" : "cid1\n";
        }

        @Override
        public String execute(String c, long timeoutSeconds) {
            commands.add(c);
            return "{\"outcome\":\"success\"}\n";
        }

        @Override
        public java.util.Optional<String> readFile(String p) { return java.util.Optional.empty(); }

        @Override
        public void executeStreaming(String c, java.util.function.Consumer<String> consumer, long timeoutSeconds) {
            commands.add(c);
            consumer.accept("{\"outcome\":\"success\",\"containerId\":\"cid1\"}");
        }
    }

    private static ExecTarget target(CommandRunner runner, String workspacePath, ContainerRuntime runtime) {
        return new ExecTarget(runner, workspacePath, SEEDLING_ID, runtime);
    }

    @Test
    void podman_everyEngineCommandUsesPodman() throws Exception {
        var runner = new RecordingRunner();
        var target = target(runner, "/h/ws", ContainerRuntime.PODMAN);
        var cliGrower = new FruitGrower(new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 60, 60)), true, null);
        var legacyGrower = new FruitGrower(null, false, null);

        Seed devfile = DevfileSeed.builder().name("n").image("img").postStartCommand(POST_START).build();
        Seed built = Seed.devcontainer().name("n").dockerfilePath("Dockerfile").buildContext("ctx").build();
        Seed compose = Seed.devcontainer().name("n").image("img").postCreateCommand(POST_START).build();

        legacyGrower.grow(target, buddedFruit(devfile)).get();
        legacyGrower.grow(target, buddedFruit(defaultSeed())).get();
        legacyGrower.grow(target, buddedFruit(built)).get();
        Fruit composeFruit = buddedFruit(compose);
        runner.psService = composeFruit.containerName();
        legacyGrower.growCompose(target, List.of(composeFruit), "compose.yml").get();
        cliGrower.grow(target, buddedFruit(defaultSeed())).get();
        cliGrower.ripen(target, runningFruit(seedWithPostStart())).join();
        legacyGrower.pick(target, runningFruit(defaultSeed())).join();
        legacyGrower.pick(target, runningFruit(defaultSeed()).withComposeProjectName("proj")).join();
        legacyGrower.ripen(target, runningFruit(seedWithPostStart())).join();
        legacyGrower.ripen(target, runningFruit(defaultSeed()).withComposeProjectName("proj")).join();
        legacyGrower.compost(target, runningFruit(defaultSeed())).join();
        legacyGrower.compost(target, runningFruit(defaultSeed()).withComposeProjectName("proj")).join();

        assertThat(runner.commands).isNotEmpty();
        assertThat(runner.commands).noneMatch(c -> c.matches("(?s).*(^|[;&| ])'?docker'?( |$).*"));
        assertThat(runner.commands)
            .filteredOn(c -> !c.startsWith("devcontainer ") && !c.startsWith("command -v "))
            .allMatch(c -> c.startsWith("podman ") || c.startsWith("'podman' "));
        assertThat(runner.commands).anyMatch(c -> c.startsWith("podman build"));
        assertThat(runner.commands).anyMatch(c -> c.startsWith("podman compose"));
        assertThat(runner.commands).anyMatch(c -> c.startsWith("podman inspect"));
        assertThat(runner.commands).anyMatch(c -> c.startsWith("podman rm -f"));
    }

    @Test
    void growViaCli_workspaceWithSpace_isQuoted() throws Exception {
        var runner = new RecordingRunner();
        var grower = new FruitGrower(new DevcontainerCli(new DevcontainerCliConfig("0.87.0", 60, 60)), true, null);

        grower.grow(target(runner, "/tmp/a b/ws", ContainerRuntime.DOCKER), buddedFruit(defaultSeed())).get();

        assertThat(runner.commands).anyMatch(c -> c.startsWith("devcontainer up")
            && c.contains("--workspace-folder '/tmp/a b/ws' "));
    }

    @Test
    void devfile_hostMountUsesWorkspacePath() throws Exception {
        var runner = new RecordingRunner();
        Seed devfile = DevfileSeed.builder().name("n").image("img").build();

        plainGrower().grow(target(runner, "/h/ws", ContainerRuntime.DOCKER), buddedFruit(devfile)).get();

        assertThat(runner.commands).anyMatch(c -> c.startsWith("docker run")
            && c.contains(" -v '/h/ws':/projects") && c.contains(" -w /projects"));
    }

    @Test
    void growViaCli_setsWorkspaceFolderFromCliResult() throws Exception {
        DevcontainerCli cli = mock(DevcontainerCli.class);
        Fruit fruit = buddedFruit(defaultSeed());
        when(cli.up(any(), eq(fruit.id()), eq(fruit.containerName()), any()))
            .thenReturn(new DevcontainerCliResult("c123", null, "vscode", "/workspaces/repo"));
        when(cli.inspectContainerName(any(), eq("c123"))).thenReturn("n");

        Fruit result = new FruitGrower(cli, true, mock(ApplicationEventPublisher.class))
            .grow(execTarget(runner()), fruit).get();

        assertThat(result.workspaceFolder()).isEqualTo("/workspaces/repo");
        assertThat(result.remoteUser()).isEqualTo("vscode");
    }

    @Test
    void growDevfile_setsWorkspaceFolderToProjects() throws Exception {
        Seed devfile = DevfileSeed.builder().name("n").image("img").build();

        Fruit result = plainGrower().grow(target(new RecordingRunner(), "/h/ws", ContainerRuntime.DOCKER),
            buddedFruit(devfile)).get();

        assertThat(result.workspaceFolder()).isEqualTo("/projects");
    }

    @Test
    void growDevfile_remoteUserNull() throws Exception {
        Seed devfile = DevfileSeed.builder().name("n").image("img").build();

        Fruit result = plainGrower().grow(target(new RecordingRunner(), "/h/ws", ContainerRuntime.DOCKER),
            buddedFruit(devfile)).get();

        assertThat(result.remoteUser()).isNull();
    }

    @Test
    void legacy_setsWorkspaceFolder() throws Exception {
        var target = target(new RecordingRunner(), "/h/ws", ContainerRuntime.DOCKER);
        Seed custom = Seed.devcontainer().name("n").image("img").workspaceFolder("/custom").build();

        assertThat(plainGrower().grow(target, buddedFruit(defaultSeed())).get().workspaceFolder())
            .isEqualTo("/workspace");
        assertThat(plainGrower().grow(target, buddedFruit(custom)).get().workspaceFolder())
            .isEqualTo("/custom");
    }

    @Test
    void legacyImage_hostMountUsesWorkspacePath_containerSideUnchanged() throws Exception {
        var runner = new RecordingRunner();

        plainGrower().grow(target(runner, "/h/ws", ContainerRuntime.DOCKER), buddedFruit(defaultSeed())).get();

        assertThat(runner.commands).anyMatch(c -> c.startsWith("docker run")
            && c.contains(" -v '/h/ws':/workspace") && c.contains(" -w '/workspace'"));
    }

    @Test
    void legacyBuild_andCompose_resolveAgainstWorkspacePath() throws Exception {
        var runner = new RecordingRunner();
        var grower = plainGrower();
        Seed built = Seed.devcontainer().name("n").dockerfilePath("Dockerfile").buildContext("ctx").build();
        Seed compose = Seed.devcontainer().name("n").image("img").build();

        grower.grow(target(runner, "/h/ws", ContainerRuntime.DOCKER), buddedFruit(built)).get();
        Fruit composeFruit = buddedFruit(compose);
        runner.psService = composeFruit.containerName();
        grower.growCompose(target(runner, "/h/ws", ContainerRuntime.DOCKER), List.of(composeFruit), "compose.yml").get();

        assertThat(runner.commands).anyMatch(c -> c.startsWith("docker build")
            && c.contains(" -f '/h/ws/Dockerfile' '/h/ws/ctx'"));
        assertThat(runner.commands).anyMatch(c -> c.startsWith("docker compose -f '/h/ws/compose.yml' up"));
    }

    @Test
    void legacy_forwardPortsAndBuildOptions_eachQuotedAsOneArgument() throws Exception {
        var runner = new RecordingRunner();
        List<String> ports = List.of("8080", "1;touch /tmp/p");
        Seed image = Seed.devcontainer().name("n").image("img").forwardPorts(ports).build();
        Seed built = Seed.devcontainer().name("n").dockerfilePath("Dockerfile")
            .buildOptions(List.of("--network=host", "--label=a b;id")).build();
        Seed devfile = DevfileSeed.builder().name("n").image("img").forwardPorts(ports).build();

        plainGrower().grow(target(runner, "/h/ws", ContainerRuntime.DOCKER), buddedFruit(image)).get();
        plainGrower().grow(target(runner, "/h/ws", ContainerRuntime.DOCKER), buddedFruit(built)).get();
        plainGrower().grow(target(runner, "/h/ws", ContainerRuntime.DOCKER), buddedFruit(devfile)).get();

        assertThat(runner.commands).filteredOn(c -> c.startsWith("docker run")).hasSize(3)
            .filteredOn(c -> !c.contains("orchard-fruit-"))
            .allMatch(c -> c.contains(" -p '8080:8080' -p '1;touch /tmp/p:1;touch /tmp/p'"));
        assertThat(runner.commands).anyMatch(c -> c.startsWith("docker build")
            && c.contains(" '--network=host' '--label=a b;id' "));
    }

    @Test
    void containers_areLabelledWithThePlotId() throws Exception {
        var runner = new RecordingRunner();
        Seed devfile = DevfileSeed.builder().name("n").image("img").build();

        plainGrower().grow(target(runner, "/h/ws", ContainerRuntime.DOCKER), buddedFruit(devfile)).get();
        plainGrower().grow(target(runner, "/h/ws", ContainerRuntime.DOCKER), buddedFruit(defaultSeed())).get();

        assertThat(runner.commands).filteredOn(c -> c.startsWith("docker run"))
            .hasSize(2)
            .allMatch(c -> c.contains(" --label 'orchard.plot.id=" + SEEDLING_ID + "'"));
    }

    @Test
    void growViaCli_marksTheWorkspaceAGitSafeDirectoryAsRoot() throws Exception {
        DevcontainerCli cli = mock(DevcontainerCli.class);
        var runner = new RecordingRunner();
        Fruit fruit = buddedFruit(defaultSeed());
        when(cli.up(any(), eq(fruit.id()), eq(fruit.containerName()), any()))
            .thenReturn(new DevcontainerCliResult("c123", null, "vscode", "/workspaces/app"));

        new FruitGrower(cli, true, mock(ApplicationEventPublisher.class))
            .grow(target(runner, "/h/ws", ContainerRuntime.PODMAN), fruit).get();

        assertThat(runner.commands).anyMatch(c -> c.startsWith("'podman' 'exec' '-u' 'root' 'c123' '/bin/sh' '-c' ")
            && c.contains("git config --system --add safe.directory '\\''/workspaces/app'\\''"));
    }

    @Test
    void growViaCli_safeDirectoryFailure_stillRipens() throws Exception {
        DevcontainerCli cli = mock(DevcontainerCli.class);
        CommandRunner runner = mock(CommandRunner.class);
        when(runner.execute(anyString())).thenAnswer(inv -> {
            if (inv.<String>getArgument(0).contains("safe.directory")) {
                throw new IOException("exit 1");
            }
            return "";
        });
        Fruit fruit = buddedFruit(defaultSeed());
        when(cli.up(any(), eq(fruit.id()), eq(fruit.containerName()), any()))
            .thenReturn(new DevcontainerCliResult("c123", null, "vscode", "/workspaces/app"));

        Fruit result = new FruitGrower(cli, true, mock(ApplicationEventPublisher.class))
            .grow(execTarget(runner), fruit).get();

        assertThat(result.state()).isEqualTo(FruitState.RIPE);
        verify(runner).execute(argThat((String c) -> c.contains("safe.directory")));
    }

    @Test
    void inContainer_commandWithSingleQuote_staysOneArgument() throws Exception {
        var runner = new RecordingRunner();
        var seed = Seed.devcontainer().name("n").image("img")
            .postStartCommand(new LifecycleCommand.Sequential(List.of("echo", "'hi';", "touch", "/tmp/x")))
            .build();

        plainGrower().ripen(target(runner, "/h/ws", ContainerRuntime.DOCKER), runningFruit(seed)).join();

        assertThat(runner.commands).contains(
            "'docker' 'exec' 'cid1' '/bin/sh' '-c' 'echo '\\''hi'\\''; touch /tmp/x'");
    }

    @Test
    void inContainer_argvCommand_isJoinedWithSpaces() throws Exception {
        var runner = new RecordingRunner();
        var seed = Seed.devcontainer().name("n").image("img")
            .postStartCommand(new LifecycleCommand.Sequential(List.of("echo", "$HOME")))
            .build();

        plainGrower().ripen(target(runner, "/h/ws", ContainerRuntime.DOCKER), runningFruit(seed)).join();

        assertThat(runner.commands).contains("'docker' 'exec' 'cid1' '/bin/sh' '-c' 'echo $HOME'");
    }

    private static ExecTarget atWorkspace(String workspacePath) {
        return argThat(t -> t != null && workspacePath.equals(t.workspacePath()));
    }

    private static ExecTarget execTarget(CommandRunner runner) {
        return new ExecTarget(runner, WORKSPACE_PATH, SEEDLING_ID, ContainerRuntime.DOCKER);
    }

    private static List<String> runCommandsFor(Seed seed, ContainerRuntime runtime, boolean gatewayAlias)
            throws Exception {
        var runner = new RecordingRunner();
        new FruitGrower().grow(new ExecTarget(runner, "/h/ws", SEEDLING_ID, runtime, gatewayAlias),
            buddedFruit(seed)).get();
        var run = runner.commands.stream().filter(c -> c.startsWith(runtime.cli() + " run -d")).toList();
        assertThat(run).hasSize(1);
        return run;
    }

    @Test
    void directRunPaths_addTheHostAliasOnlyOnDockerWithTheAliasRequested() throws Exception {
        Seed devfile = DevfileSeed.builder().name("n").image("img").build();
        for (Seed seed : List.of(devfile, defaultSeed())) {
            assertThat(runCommandsFor(seed, ContainerRuntime.DOCKER, true).getFirst())
                .contains(" --add-host 'host.docker.internal:host-gateway'");
            assertThat(runCommandsFor(seed, ContainerRuntime.DOCKER, false).getFirst()).doesNotContain("--add-host");
            assertThat(runCommandsFor(seed, ContainerRuntime.PODMAN, true).getFirst()).doesNotContain("--add-host");
        }
    }
}
