package dev.orchard.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class GitCloneCommandTest {
    private static final String TOKEN = "gh'p$tok\"en";

    @Test
    void tokenNeverAppearsInCommand() {
        String cmd = GitCloneCommand.command("git", "main", "https://github.com/o/r.git", "/ws", false, true);
        assertThat(cmd).doesNotContain(TOKEN).contains("ORCHARD_GIT_TOKEN");
    }

    @Test
    void stdinIsTokenPlusNewline() {
        assertThat(GitCloneCommand.stdin(TOKEN)).isEqualTo((TOKEN + "\n").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void stdinAcceptsOneTrailingNewlineOrCrlf() {
        assertThat(GitCloneCommand.stdin(TOKEN + "\n")).isEqualTo((TOKEN + "\n").getBytes(StandardCharsets.UTF_8));
        assertThat(GitCloneCommand.stdin(TOKEN + "\r\n")).isEqualTo((TOKEN + "\n").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void stdinRejectsCarriageReturnInToken() {
        assertThatThrownBy(() -> GitCloneCommand.stdin("abc\rdef")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stdinRejectsNewlineInToken() {
        assertThatThrownBy(() -> GitCloneCommand.stdin("abc\ndef")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stdinIsNullWithoutToken() {
        assertThat(GitCloneCommand.stdin(null)).isNull();
    }

    @Test
    void publicCloneIsUnchanged() {
        assertThat(GitCloneCommand.command("git", "main", "https://github.com/o/r.git", "/ws", false, false))
            .isEqualTo("git clone --branch 'main' --depth 1 -- 'https://github.com/o/r.git' '/ws'");
    }

    @Test
    void containerTokenCloneKeepsLockdownExceptHelper() {
        String cmd = GitCloneCommand.command("git", "main", "https://github.com/o/r.git", "/ws", true, true);
        assertThat(cmd).contains("GIT_CONFIG_GLOBAL=/dev/null").contains("core.hooksPath=/dev/null")
            .contains("ORCHARD_GIT_TOKEN").doesNotContain("credential.helper= ");
    }
}
