package dev.orchard.greenhouse;

import dev.orchard.core.model.DevcontainerSeed;
import dev.orchard.core.model.LifecycleCommand;
import dev.orchard.greenhouse.config.GreenhouseConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ImageBuilderPostCreateTest {

    @TempDir
    Path repoDir;

    @Test
    void postCreate_argvIsJoinedWithSpacesInItsRunLine() throws Exception {
        // No engine accepts an upper-case image name (and there may be none): the build fails and leaves
        // the generated Dockerfile behind.
        DevcontainerSeed seed = DevcontainerSeed.devcontainer()
            .image("Not/AnImage")
            .postCreateCommand(new LifecycleCommand.Sequential(List.of("echo", "$HOME")))
            .build();
        GreenhouseConfig config = mock(GreenhouseConfig.class);
        when(config.imageReference(anyString())).thenReturn("registry.invalid/r:main");
        ImageBuilder builder = new ImageBuilder(config);

        assertThatThrownBy(() -> builder.buildImage("https://example.com/r.git", "main", seed, repoDir))
            .isInstanceOf(IOException.class);

        assertThat(Files.readString(repoDir.resolve(".orchard-prebuild.Dockerfile")))
            .isEqualTo("FROM Not/AnImage\nRUN echo $HOME\n");
    }
}
