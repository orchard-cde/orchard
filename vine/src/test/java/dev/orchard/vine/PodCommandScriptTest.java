package dev.orchard.vine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs what {@link PodCommandRunner} sends to a pod, from {@code /bin/sh} onwards, in a local shell.
 * Needs GNU coreutils {@code timeout}, as the pod does.
 */
@Timeout(30)
class PodCommandScriptTest {

    @TempDir
    Path dir;

    private String path;

    private record Result(int exitCode, String stdout) {
    }

    @BeforeEach
    void putGnuTimeoutOnThePath() throws Exception {
        Path gnu = Stream.of(System.getenv("PATH").split(":"))
            .flatMap(entry -> Stream.of(Path.of(entry, "timeout"), Path.of(entry, "gnutimeout")))
            .filter(PodCommandScriptTest::isGnu)
            .findFirst()
            .orElse(null);
        assumeTrue(gnu != null, "GNU coreutils timeout is not installed");
        Files.createSymbolicLink(dir.resolve("timeout"), gnu);
        path = dir + ":" + System.getenv("PATH");
    }

    private static boolean isGnu(Path candidate) {
        if (!Files.isExecutable(candidate)) {
            return false;
        }
        try {
            Process process = new ProcessBuilder(candidate.toString(), "--version").start();
            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                .contains("GNU coreutils");
        } catch (IOException e) {
            return false;
        }
    }

    private Result run(String command, byte[] stdin, long timeoutSeconds) throws Exception {
        List<String> argv = ReflectionTestUtils.invokeMethod(PodCommandRunner.class, "argv",
            command, stdin, timeoutSeconds);
        ProcessBuilder builder = new ProcessBuilder(argv.subList(argv.indexOf("/bin/sh"), argv.size()))
            .redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("PATH", path);
        Process process = builder.start();
        if (stdin != null) {
            // The pipe stays open, as it does over exec.
            Thread.ofVirtual().start(() -> {
                try {
                    OutputStream out = process.getOutputStream();
                    out.write(stdin);
                    out.flush();
                } catch (IOException ignored) {
                    // the script exited without reading everything
                }
            });
        }
        try {
            int exitCode = process.waitFor();
            return new Result(exitCode, new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            process.destroyForcibly();
        }
    }

    /** Whether the process whose pid is in {@code pidFile} is gone, allowing a moment for it to be reaped. */
    private boolean died(Path pidFile) throws Exception {
        long pid = Long.parseLong(Files.readString(pidFile).strip());
        for (int i = 0; i < 40; i++) {
            if (ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty()) {
                return true;
            }
            Thread.sleep(50);
        }
        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        return false;
    }

    @Test
    void commandIgnoringSigtermIsKilled() throws Exception {
        Path pid = dir.resolve("pid");

        Result result = run("trap '' TERM; sleep 20 >/dev/null & echo $! > " + pid + "; wait", null, 1);

        assertThat(result.exitCode()).isEqualTo(137);
        assertThat(died(pid)).isTrue();
    }

    @Test
    void grandchildIgnoringSigtermDiesWithItsDeadParent() throws Exception {
        Path pid = dir.resolve("pid");

        Result result = run("(trap '' TERM; exec sleep 20 >/dev/null) & echo $! > " + pid + "; wait", null, 1);

        assertThat(result.exitCode()).isEqualTo(124);
        assertThat(died(pid)).isTrue();
    }

    @Test
    void exitCodesAndSignalsAreUnchanged() throws Exception {
        assertThat(run("echo hi", null, 10)).isEqualTo(new Result(0, "hi\n"));
        assertThat(run("exit 3", null, 10).exitCode()).isEqualTo(3);
        assertThat(run("exit 124", null, 10).exitCode()).isEqualTo(124);
        assertThat(run("kill -KILL $$", null, 10).exitCode()).isEqualTo(137);
        assertThat(run("kill -INT $$; echo ignored", null, 10).exitCode()).isEqualTo(130);
    }

    @Test
    void stdinReachesTheCommand() throws Exception {
        assertThat(run("cat", "tok\n".getBytes(StandardCharsets.UTF_8), 10)).isEqualTo(new Result(0, "tok\n"));
    }

    @Test
    void largeUnreadStdinDoesNotHideTheExitCode() throws Exception {
        assertThat(run("exit 3", new byte[1 << 20], 10).exitCode()).isEqualTo(3);
    }

    /** An {@code env} without {@code --default-signal}, as BusyBox's is. */
    private void putAnEnvWithoutDefaultSignalOnThePath() throws Exception {
        Path env = Files.writeString(dir.resolve("env"), "#!/bin/sh\necho 'env: unrecognized option' >&2\nexit 1\n");
        assertThat(env.toFile().setExecutable(true)).isTrue();
    }

    @Test
    void anEnvWithoutDefaultSignalStillRunsTheCommand() throws Exception {
        putAnEnvWithoutDefaultSignalOnThePath();

        assertThat(run("echo hi; exit 3", null, 10)).isEqualTo(new Result(3, "hi\n"));
        assertThat(run("cat", "tok\n".getBytes(StandardCharsets.UTF_8), 10)).isEqualTo(new Result(0, "tok\n"));
    }

    @Test
    void anEnvWithoutDefaultSignalStillKillsWhatOverruns() throws Exception {
        putAnEnvWithoutDefaultSignalOnThePath();
        Path pid = dir.resolve("pid");

        Result result = run("(trap '' TERM; exec sleep 20 >/dev/null) & echo $! > " + pid + "; wait", null, 1);

        assertThat(result.exitCode()).isEqualTo(124);
        assertThat(died(pid)).isTrue();
    }

    @Test
    void commandReadingStdinIsStillKilled() throws Exception {
        Path pid = dir.resolve("pid");

        Result result = run("trap '' TERM; sleep 20 >/dev/null & echo $! > " + pid + "; wait",
            new byte[1 << 20], 1);

        assertThat(result.exitCode()).isEqualTo(124);
        assertThat(died(pid)).isTrue();
    }
}
