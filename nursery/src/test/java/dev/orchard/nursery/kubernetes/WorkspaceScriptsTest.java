package dev.orchard.nursery.kubernetes;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code read.sh} and {@code place.sh}, run by a local shell against repositories with links. */
class WorkspaceScriptsTest {

    @TempDir
    Path dir;
    private Path workspace;
    private Path outside;

    @BeforeEach
    void directories() throws IOException {
        workspace = Files.createDirectory(dir.resolve("work space"));
        outside = Files.createDirectory(dir.resolve("outside"));
        Files.writeString(outside.resolve("secret"), "secret");
    }

    private String run(String script, String stdin, Path... arguments) throws Exception {
        Path file = dir.resolve(script);
        try (InputStream in = getClass().getResourceAsStream("/kubernetes/" + script)) {
            Files.write(file, in.readAllBytes());
        }
        var command = new java.util.ArrayList<>(java.util.List.of("sh", file.toString()));
        for (Path argument : arguments) {
            command.add(argument.toString());
        }
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var input = process.getOutputStream()) {
            input.write(stdin.getBytes(StandardCharsets.UTF_8));
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).isZero();
        return output;
    }

    @Test
    void readsOnlyWhatIsInTheWorkspace() throws Exception {
        Files.writeString(workspace.resolve("compose.yml"), "inside");
        Files.createSymbolicLink(workspace.resolve("within"), Path.of("compose.yml"));
        Files.createSymbolicLink(workspace.resolve("escaping"), outside.resolve("secret"));
        Files.createSymbolicLink(workspace.resolve("endless"), Path.of("/dev/zero"));

        assertThat(run("read.sh", "", workspace, workspace.resolve("within"))).isEqualTo("inside");
        assertThat(run("read.sh", "", workspace, workspace.resolve("escaping"))).isEmpty();
        assertThat(run("read.sh", "", workspace, workspace.resolve("endless"))).isEmpty();
        assertThat(run("read.sh", "", workspace, workspace.resolve("absent"))).isEmpty();
    }

    /** One byte more than the limit is enough for the reader to tell. */
    @Test
    void readsNoMoreThanItsLimit() throws Exception {
        Files.writeString(workspace.resolve("big"), "x".repeat(3 << 20));

        assertThat(run("read.sh", "", workspace, workspace.resolve("big"))).hasSize((1 << 20) + 1);
    }

    @Test
    void aLinkedFileIsReplacedNotWrittenThrough() throws Exception {
        Files.createSymbolicLink(workspace.resolve("devcontainer.json"), outside.resolve("secret"));

        run("place.sh", "new", workspace, Path.of("devcontainer.json"));

        assertThat(outside.resolve("secret")).hasContent("secret");
        assertThat(workspace.resolve("devcontainer.json")).isRegularFile().hasContent("new");
        assertThat(Files.isSymbolicLink(workspace.resolve("devcontainer.json"))).isFalse();
    }

    @Test
    void aLinkedDirectoryIsNotWrittenThrough() throws Exception {
        Files.createSymbolicLink(workspace.resolve(".devcontainer"), outside);
        Path real = Files.createDirectory(workspace.resolve("config"));
        Files.writeString(real.resolve("Dockerfile"), "FROM x");
        Files.createSymbolicLink(workspace.resolve("linked"), Path.of("config"));

        run("place.sh", "new", workspace, Path.of(".devcontainer/devcontainer.json"));
        run("place.sh", "new", workspace, Path.of("linked/devcontainer.json"));

        assertThat(outside.resolve("devcontainer.json")).doesNotExist();
        assertThat(real.resolve("devcontainer.json")).doesNotExist();
        assertThat(workspace.resolve(".devcontainer/devcontainer.json")).hasContent("new");
        // What a link within the workspace led to is still beside the written file.
        assertThat(workspace.resolve("linked/Dockerfile")).hasContent("FROM x");
    }
}
