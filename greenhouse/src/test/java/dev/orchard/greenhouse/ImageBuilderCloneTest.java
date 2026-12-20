package dev.orchard.greenhouse;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ImageBuilderCloneTest {

    @Test
    void cloneArgsDisableCredentialHelpers() {
        assertThat(ImageBuilder.cloneArgs("https://github.com/o/r.git", "main", Path.of("/w/repo")))
            .containsSubsequence("-c", "credential.helper=");
    }

    @Test
    void cloneEnvDisablesGlobalConfigAndPrompts() {
        assertThat(ImageBuilder.cloneEnv())
            .containsEntry("GIT_TERMINAL_PROMPT", "0")
            .containsEntry("GIT_CONFIG_GLOBAL", "/dev/null")
            .containsEntry("GIT_CONFIG_NOSYSTEM", "1");
    }
}
