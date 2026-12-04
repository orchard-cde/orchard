package dev.orchard.vine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies {@link SshExecutor#buildSshCommand} wires the target's address/port into the shared
 * {@link SshCommandBuilder} and carries the liveness options through. Exhaustive argv coverage
 * lives in {@link SshCommandBuilderTest}; real SSH integration is covered by FruitGrowerIT.
 */
class SshExecutorCommandTest {

    private static final Path KEY = Path.of("/k/key");

    @TempDir
    Path tmp;

    @Test
    void buildSshCommand_usesTheGivenKeyPath() throws IOException {
        Path key = Files.createFile(tmp.resolve("key"));

        List<String> argv = new SshExecutor("h", 22, UUID.randomUUID(), key).buildSshCommand("x");

        assertThat(argv).containsSubsequence("-i", key.toString());
    }

    @Test
    void buildSshCommand_ignoresTheSystemProperty() throws IOException {
        Path key = Files.createFile(tmp.resolve("key"));
        Path other = Files.createFile(tmp.resolve("other"));
        String previous = System.getProperty("orchard.ssh.key-path");
        System.setProperty("orchard.ssh.key-path", other.toString());
        try {
            List<String> argv = new SshExecutor("h", 22, UUID.randomUUID(), key).buildSshCommand("x");

            assertThat(argv).contains(key.toString()).doesNotContain(other.toString());
        } finally {
            if (previous == null) {
                System.clearProperty("orchard.ssh.key-path");
            } else {
                System.setProperty("orchard.ssh.key-path", previous);
            }
        }
    }

    @Test
    void wiresTargetAndLivenessOptions() {
        List<String> argv = new SshExecutor("10.0.0.1", 2222, UUID.randomUUID(), KEY).buildSshCommand("echo hi");

        assertThat(argv).startsWith("ssh");
        // The liveness option must be a tight `-o ServerAliveInterval=15` pair (issue #138).
        int idx = argv.indexOf("ServerAliveInterval=15");
        assertThat(idx).isGreaterThanOrEqualTo(1);
        assertThat(argv.get(idx - 1)).isEqualTo("-o");

        assertThat(argv).containsSubsequence("-p", "2222");
        assertThat(argv).containsSubsequence("-o", "ServerAliveCountMax=4");
        assertThat(argv).contains("cultivator@10.0.0.1");
        assertThat(argv).endsWith("echo hi");
    }

    @Test
    void execute_withStdin_argvUnchanged() {
        SshExecutor executor = new SshExecutor("10.0.0.1", 2222, UUID.randomUUID(), KEY);

        assertThat(executor.buildSshCommand("echo hi")).startsWith("ssh").doesNotContain("-n")
            .containsSubsequence("-p", "2222").endsWith("cultivator@10.0.0.1", "echo hi");
    }
}
