package org.orchard.nursery;

import org.orchard.core.model.ContainerRuntime;
import org.orchard.vine.CommandRunner;
import org.orchard.vine.ContainerCommandRunner;
import org.orchard.vine.ExecTarget;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Drives the installed {@code devcontainer} CLI against a stand-in {@code docker} that records its
 * arguments and fails at container creation, so the CLI's own flag parsing and config reading are
 * exercised without an engine. Skipped when the CLI is not on the PATH.
 */
class DevcontainerCliRealTest {

    private static final String ALIAS = "host.docker.internal:host-gateway";

    @BeforeAll
    static void requireTheCli() throws InterruptedException {
        try {
            new ContainerCommandRunner(null).execute("devcontainer --version", 60);
        } catch (IOException missing) {
            assumeTrue(false, "devcontainer CLI not installed");
        }
    }

    /** What the stand-in docker saw: every invocation, plus the compose files passed to {@code up}. */
    private record Seen(List<String> outcome, String log) {}

    private static Seen up(Path root, String config, boolean gatewayAlias) throws Exception {
        Path workspace = root.resolve("ws");
        Files.createDirectories(workspace.resolve(".devcontainer"));
        Files.writeString(workspace.resolve(".devcontainer/devcontainer.json"), config);
        Files.writeString(workspace.resolve(".devcontainer/compose.yml"),
            "services:\n  app:\n    image: ubuntu\n");
        Path log = Files.createFile(root.resolve("docker.log"));
        Path docker = root.resolve("docker");
        Files.writeString(docker, """
            #!/bin/sh
            echo "ARGS $*" >> LOG
            case "$*" in
              *"config --format json"*) echo '{"services":{"app":{"image":"ubuntu"}}}' ;;
              *"compose"*" config"*) printf 'services:\\n  app:\\n    image: ubuntu\\n' ;;
              *"compose"*version*) echo 'Docker Compose version v2.29.0' ;;
              *"compose"*" up "*)
                for arg in "$@"; do
                  case "$arg" in *compose.yml) echo "FILE $arg $(cat "$arg")" >> LOG ;; esac
                done
                exit 1 ;;
              *buildx*) exit 1 ;;
              version*|-v) echo 'Docker version 27.0.0' ;;
              "inspect --type image"*)
                echo '[{"Id":"sha256:1","Architecture":"amd64","Os":"linux","Config":{"User":"root","Env":[],"Labels":{}}}]' ;;
              run*) exit 1 ;;
            esac
            """.replace("LOG", log.toString()));
        Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwxr-xr-x"));

        List<String> lines = new ArrayList<>();
        CommandRunner local = new ContainerCommandRunner(null);
        CommandRunner standIn = new CommandRunner() {
            @Override
            public String execute(String c) throws IOException, InterruptedException {
                return execute(c, 60);
            }

            @Override
            public String execute(String c, long timeout) throws IOException, InterruptedException {
                return local.execute(c.replaceFirst("^docker ", docker + " "), timeout);
            }

            @Override
            public String execute(String c, byte[] stdin, long timeout) throws IOException, InterruptedException {
                return local.execute(c, stdin, timeout);
            }

            @Override
            public Optional<String> readFile(String path) {
                return local.readFile(path);
            }

            @Override
            public void executeStreaming(String c, Consumer<String> consumer, long timeout)
                    throws IOException, InterruptedException {
                local.executeStreaming(c + " --docker-path " + docker, consumer, timeout);
            }
        };
        var cli = new DevcontainerCli(new DevcontainerCliConfig("0.93.0", 120, 60));
        var target = new ExecTarget(standIn, workspace.toString(), UUID.randomUUID(), ContainerRuntime.DOCKER,
            gatewayAlias);

        assertThatThrownBy(() -> cli.up(target, UUID.randomUUID(), "fruit", lines::add)).isInstanceOf(Exception.class);
        return new Seen(lines, Files.readString(log));
    }

    @Test
    void theOverrideConfigIsAcceptedAndItsRunArgsReachDockerRun(@TempDir Path root) throws Exception {
        Seen seen = up(root, "{\"image\": \"ubuntu\"}", true);

        assertThat(seen.outcome()).noneMatch(l -> l.contains("Filename must be"));
        assertThat(seen.log().lines().filter(l -> l.startsWith("ARGS run "))).singleElement().asString()
            .contains("--add-host " + ALIAS);
    }

    @Test
    void withoutTheAliasDockerRunGetsNone(@TempDir Path root) throws Exception {
        Seen seen = up(root, "{\"image\": \"ubuntu\"}", false);

        assertThat(seen.log().lines().filter(l -> l.startsWith("ARGS run "))).singleElement().asString()
            .doesNotContain("--add-host");
    }

    @Test
    void theComposeOverrideFileReachesComposeUp(@TempDir Path root) throws Exception {
        Seen seen = up(root, "{\"dockerComposeFile\": \"compose.yml\", \"service\": \"app\"}", true);

        assertThat(seen.log().lines().filter(l -> l.startsWith("FILE ")))
            .anyMatch(l -> l.contains(ALIAS) && l.contains("extra_hosts"));
    }
}
