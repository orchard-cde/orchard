package dev.orchard.nursery.kubernetes;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code enter.sh} run in real containers, with util-linux's {@code su} (Debian) and BusyBox's (Alpine).
 * Skipped without a docker or podman engine that can run them.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EnterScriptTest {

    private static final String DEBIAN = "docker.io/library/debian:bookworm-slim";
    private static final String ALPINE = "docker.io/library/alpine:3.22";

    private static final String DEFAULTS = """
        orchard_user='dev'
        orchard_workdir='/work space'
        orchard_remote_env() {
        :
        export GREETING='it'\\''s $HOME'
        export FROM_HOME="${HOME-}"'/bin'
        export OVERRIDDEN='by remoteEnv'
        unset GONE
        }
        """;

    private record Result(int status, String out, String err) {}

    private final Map<String, String> containers = new HashMap<>();
    private String engine;

    @AfterAll
    void removeContainers() throws Exception {
        for (String container : containers.values()) {
            run(null, engine, "rm", "-f", "-t", "0", container);
        }
    }

    /** The name of a running container of {@code image} with a user {@code dev} and enter installed. */
    private String container(String image) throws Exception {
        if (engine == null) {
            engine = Stream.of("docker", "podman").filter(EnterScriptTest::answers).findFirst().orElse(null);
        }
        assumeTrue(engine != null, "no docker or podman engine");
        String name = containers.get(image);
        if (name != null) {
            return name;
        }
        name = "orchard-enter-test-" + UUID.randomUUID();
        Result started = run(null, engine, "run", "-d", "--name", name, "-e", "GONE=x", "-e", "KEPT=from the pod",
            "-e", "PATH=/opt/tool:/usr/sbin:/usr/bin:/sbin:/bin", image, "sleep", "3600");
        assumeTrue(started.status() == 0, () -> "cannot run " + image + ": " + started.err());
        containers.put(image, name);
        String addUser = image.equals(ALPINE)
            ? "adduser -D -s /bin/sh dev && addgroup extra"
            // PAM's pam_env applies this file to su, over the image's own PATH.
            : "useradd -m -s /bin/bash dev && groupadd extra && echo PATH=/pam/path >/etc/environment";
        sh(name, addUser + " && mkdir -p /.orchard '/work space' /tmp/other && chmod 755 '/work space'", null);
        try (InputStream enter = getClass().getResourceAsStream("/kubernetes/enter.sh")) {
            sh(name, "cat >/.orchard/enter && chmod 755 /.orchard/enter",
                new String(enter.readAllBytes(), StandardCharsets.UTF_8));
        }
        sh(name, "cat >/.orchard/defaults", DEFAULTS);
        return name;
    }

    private static boolean answers(String command) {
        try {
            return run(null, command, "info").status() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void sh(String container, String script, String stdin) throws Exception {
        Result result = run(stdin, engine, "exec", "-i", container, "sh", "-c", script);
        assertThat(result.status()).as(result.err()).isZero();
    }

    private Result enter(String image, String stdin, String... arguments) throws Exception {
        String container = container(image);
        List<String> command = new ArrayList<>(List.of(engine, "exec", "-i", container, "/.orchard/enter"));
        command.addAll(Arrays.asList(arguments));
        return run(stdin, command.toArray(String[]::new));
    }

    private static Result run(String stdin, String... command) throws IOException, InterruptedException {
        Path out = Files.createTempFile("enter", ".out");
        Path err = Files.createTempFile("enter", ".err");
        try {
            Process process = new ProcessBuilder(command)
                .redirectOutput(out.toFile()).redirectError(err.toFile()).start();
            try (var input = process.getOutputStream()) {
                if (stdin != null) {
                    input.write(stdin.getBytes(StandardCharsets.UTF_8));
                }
            }
            if (!process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("timed out: " + String.join(" ", command));
            }
            return new Result(process.exitValue(), Files.readString(out), Files.readString(err));
        } finally {
            Files.delete(out);
            Files.delete(err);
        }
    }

    private String output(String image, String... arguments) throws Exception {
        Result result = enter(image, null, arguments);
        assertThat(result.status()).as(result.err()).isZero();
        return result.out();
    }

    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void argumentsReachTheCommandUnaltered(String image) throws Exception {
        String[] arguments = {"a b", "it's", "\"q\"", "$HOME", "$(id)", "", "-u", "root", "-c", "--", "*", "x\ny"};
        List<String> command = new ArrayList<>(List.of("printf", "[%s]"));
        command.addAll(Arrays.asList(arguments));

        assertThat(output(image, command.toArray(String[]::new)))
            .isEqualTo("[" + String.join("][", arguments) + "]");
    }

    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void switchesToTheDefaultUserAndWorkingDirectory(String image) throws Exception {
        assertThat(output(image, "sh", "-c", "id -un; pwd; echo \"$HOME|$USER|$LOGNAME|$SHELL\""))
            .isEqualTo("dev\n/work space\n/home/dev|dev|dev|" + (image.equals(ALPINE) ? "/bin/sh" : "/bin/bash")
                + "\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void appliesRemoteEnvAndKeepsThePodsEnvironment(String image) throws Exception {
        assertThat(output(image, "sh", "-c",
            "printf '%s\\n' \"$GREETING\" \"$FROM_HOME\" \"${GONE-unset}\" \"$KEPT\" \"$PATH\""))
            .isEqualTo("it's $HOME\n/home/dev/bin\nunset\nfrom the pod\n/opt/tool:/usr/sbin:/usr/bin:/sbin:/bin\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void takesAUserADirectoryAndVariables(String image) throws Exception {
        assertThat(output(image, "-u", "root", "-w", "/tmp/other", "-e", "OVERRIDDEN=two  words 'and' $more",
            "-e", "EMPTY=", "sh", "-c", "id -un; pwd; echo \"$HOME\"; echo \"$OVERRIDDEN\"; echo \"${EMPTY-unset}\""))
            .isEqualTo("root\n/tmp/other\n/root\ntwo  words 'and' $more\n\n");
        // Switching user passes the options on.
        assertThat(output(image, "-w", "/tmp", "-e", "OVERRIDDEN=1 2", "sh", "-c",
            "id -un; pwd; echo \"$OVERRIDDEN\""))
            .isEqualTo("dev\n/tmp\n1 2\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void findsAUserByNumber(String image) throws Exception {
        String uid = output(image, "id", "-u").strip();

        assertThat(output(image, "-u", uid, "id", "-un")).isEqualTo("dev\n");
        assertThat(output(image, "-u", "0:0", "id", "-un")).isEqualTo("root\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void passesTheExitStatusAndStandardInputThrough(String image) throws Exception {
        assertThat(enter(image, null, "sh", "-c", "exit 7").status()).isEqualTo(7);
        Result result = enter(image, "from stdin\nsecond line", "cat");

        assertThat(result.status()).as(result.err()).isZero();
        assertThat(result.out()).isEqualTo("from stdin\nsecond line");
    }

    /** Opening /dev/tty fails in a new session, which is where a shell loses job control. */
    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void keepsTheControllingTerminal(String image) throws Exception {
        Result result = run(null, engine(image), "exec", "-t", container(image), "/.orchard/enter",
            "sh", "-c", "id -un; (: </dev/tty) && echo has a terminal");

        assertThat(result.out()).contains("dev", "has a terminal");
    }

    private String engine(String image) throws Exception {
        container(image);
        return engine;
    }

    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void namesAnUnknownUser(String image) throws Exception {
        Result result = enter(image, null, "-u", "nobody-here", "true");

        assertThat(result.status()).isEqualTo(126);
        assertThat(result.err()).contains("no user nobody-here");
    }

    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void takesAGroupWhereTheImageCanChooseOne(String image) throws Exception {
        Result result = enter(image, null, "-u", "dev:extra", "sh", "-c", "id -un; id -gn; echo \"$PATH\"");

        if (image.equals(ALPINE)) {
            assertThat(result.status()).isEqualTo(126);
            assertThat(result.err()).contains("setpriv");
        } else {
            assertThat(result.out()).as(result.err())
                .isEqualTo("dev\nextra\n/opt/tool:/usr/sbin:/usr/bin:/sbin:/bin\n");
        }
    }
}
