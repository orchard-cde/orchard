package dev.orchard.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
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

    private record HelperResult(String out, int exit) {}

    private static HelperResult runHelper(String op, String input) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder("sh", "-c", GitCloneCommand.credentialHelper().substring(1) + " \"$@\"", "helper", op);
        pb.environment().put("ORCHARD_GIT_TOKEN", "test-token-123");
        Process p = pb.start();
        try (var os = p.getOutputStream()) {
            os.write(input.getBytes(StandardCharsets.UTF_8));
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new HelperResult(out, p.waitFor());
    }

    @Test
    void helperAnswersGetForHttpsGithub() throws Exception {
        HelperResult r = runHelper("get", "protocol=https\nhost=github.com\n\n");
        assertThat(r.out()).contains("password=test-token-123").contains("username=x-access-token");
        assertThat(r.exit()).isZero();
    }

    @Test
    void helperIgnoresOtherHosts() throws Exception {
        HelperResult r = runHelper("get", "protocol=https\nhost=gitlab.com\n\n");
        assertThat(r.out()).isEmpty();
        assertThat(r.exit()).isNotZero();
    }

    @Test
    void helperIgnoresPlainHttp() throws Exception {
        assertThat(runHelper("get", "protocol=http\nhost=github.com\n\n").out()).isEmpty();
    }

    @Test
    void helperIgnoresStoreOperation() throws Exception {
        assertThat(runHelper("store", "protocol=https\nhost=github.com\n\n").out()).isEmpty();
    }
}
