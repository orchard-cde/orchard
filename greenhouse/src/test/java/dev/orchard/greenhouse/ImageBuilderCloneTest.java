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

    @Test
    void inheritedCredentialSourcesAreRemoved() {
        ProcessBuilder pb = new ProcessBuilder("true");
        pb.environment().put("GIT_ASKPASS", "/bin/askpass");
        pb.environment().put("SSH_ASKPASS", "/bin/askpass");
        pb.environment().put("SSH_AUTH_SOCK", "/tmp/agent");
        pb.environment().put("GIT_CONFIG_PARAMETERS", "'credential.helper=store'");

        ImageBuilder.applyProcessEnv(pb.environment(), ImageBuilder.cloneProcessEnv());

        assertThat(pb.environment())
            .doesNotContainKeys("GIT_ASKPASS", "SSH_ASKPASS", "SSH_AUTH_SOCK", "GIT_CONFIG_PARAMETERS")
            .containsEntry("GIT_TERMINAL_PROMPT", "0")
            .containsEntry("GIT_SSH_COMMAND",
                "ssh -F /dev/null -o BatchMode=yes -o IdentitiesOnly=yes -o IdentityFile=/dev/null");
    }
}
