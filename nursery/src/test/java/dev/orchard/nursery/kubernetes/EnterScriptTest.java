package dev.orchard.nursery.kubernetes;

import dev.orchard.nursery.kubernetes.ScriptContainers.Result;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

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

    private final Map<String, String> containers = new HashMap<>();
    private final ScriptContainers engine = new ScriptContainers();

    @AfterAll
    void removeContainers() throws Exception {
        engine.close();
    }

    /** The name of a running container of {@code image} with a user {@code dev} and enter installed. */
    private String container(String image) throws Exception {
        String name = containers.get(image);
        if (name != null) {
            return name;
        }
        name = engine.start(image, "-e", "GONE=x", "-e", "KEPT=from the pod",
            "-e", "PATH=/opt/tool:/usr/sbin:/usr/bin:/sbin:/bin");
        containers.put(image, name);
        String addUser = image.equals(ALPINE)
            ? "adduser -D -s /bin/sh dev && addgroup extra"
            // PAM's pam_env applies this file to su, over the image's own PATH.
            : "useradd -m -s /bin/bash dev && groupadd extra && echo PATH=/pam/path >/etc/environment";
        engine.sh(name, addUser + " && mkdir -p /.orchard '/work space' /tmp/other && chmod 755 '/work space'"
            // The last lines of both files, with no newline after them.
            + " && printf 'last:x:2000:3000::/tmp:/bin/sh' >>/etc/passwd && printf 'tail:x:3000:' >>/etc/group"
            // PAM refuses a user with no shadow entry.
            + " && echo 'last:*:::::::' >>/etc/shadow");
        engine.install(name, "enter.sh", "/.orchard/enter");
        engine.write(name, "/.orchard/defaults", DEFAULTS);
        return name;
    }

    private Result enter(String image, String stdin, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("/.orchard/enter"));
        command.addAll(Arrays.asList(arguments));
        return engine.exec(container(image), stdin, command.toArray(String[]::new));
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
        String container = container(image);

        Result result = ScriptContainers.run(null, engine.engine(), "exec", "-t", container, "/.orchard/enter",
            "sh", "-c", "id -un; (: </dev/tty) && echo has a terminal");

        assertThat(result.out()).contains("dev", "has a terminal");
    }

    /** The entry {@code unpack.sh} adds for a number that has none, which PAM must let su take. */
    @Test
    void switchesToANumericUserThatUnpackingListed() throws Exception {
        // The file's last line has no newline, which unpack.sh adds first.
        engine.sh(container(DEBIAN), "printf '\\norchard-1001:*:1001:0::/:/bin/sh\\n' >>/etc/passwd");

        assertThat(output(DEBIAN, "-u", "1001", "-w", "/tmp", "sh", "-c", "id -u; id -g; echo \"$HOME\""))
            .isEqualTo("1001\n0\n/\n");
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

    @ParameterizedTest
    @ValueSource(strings = {DEBIAN, ALPINE})
    void readsTheLastLinesWithoutANewline(String image) throws Exception {
        // By number: musl itself cannot read the name of an unterminated group.
        assertThat(output(image, "-u", "last:tail", "-w", "/tmp", "sh", "-c", "id -u; id -g"))
            .isEqualTo("2000\n3000\n");
    }
}
