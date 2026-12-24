package dev.orchard.nursery.kubernetes;

import dev.orchard.nursery.kubernetes.ScriptContainers.Result;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code unpack.sh} against hostile images and workspaces, in the unpack pod's own base image.
 * {@code umoci} is replaced by one that copies {@code /fixture} as the unpacked filesystem.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UnpackScriptTest {

    private static final String UBUNTU = "docker.io/library/ubuntu:26.04";

    private final ScriptContainers engine = new ScriptContainers();
    private String container;

    @BeforeEach
    void freshFixture() throws Exception {
        if (container == null) {
            String name = engine.start(UBUNTU);
            engine.install(name, "unpack.sh", "/unpack.sh");
            engine.write(name, "/usr/local/bin/umoci", """
                #!/bin/sh
                case $1 in
                    ls) echo latest ;;
                    unpack) mkdir -p "$4" && cp -a /fixture "$4/rootfs" ;;
                esac
                """);
            container = name;
        }
        sh("""
            rm -rf /v /fixture /tmp/orchard /tmp/outside /tmp/ws
            mkdir -p /v /fixture/etc /tmp/orchard /tmp/outside /tmp/ws
            echo secret >/tmp/outside/secret
            printf 'root:x:0:0::/root:/bin/sh\\ndev:x:1000:1000::/home/dev:/bin/sh\\n' >/fixture/etc/passwd
            printf 'root:x:0:\\ndev:x:1000:\\n' >/fixture/etc/group
            echo hello >/tmp/ws/file
            tar -cf /tmp/orchard/image.tar -T /dev/null
            tar -C /tmp/ws -cf /tmp/orchard/workspace.tar .
            """);
    }

    @AfterAll
    void removeContainer() throws Exception {
        engine.close();
    }

    private String sh(String script) throws Exception {
        return engine.sh(container, script);
    }

    private Result unpack(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("sh", "/unpack.sh"));
        command.addAll(Arrays.asList(arguments));
        return engine.exec(container, null, command.toArray(String[]::new));
    }

    private List<String> rootDirs() throws Exception {
        Result result = unpack("dev", "dev");
        assertThat(result.status()).as(result.err()).isZero();
        return JsonMapper.shared().readTree(result.out()).path("rootDirs").valueStream()
            .map(dir -> dir.asString()).toList();
    }

    @Test
    void anOrchardDirectoryInTheImageIsReplaced() throws Exception {
        sh("mkdir /fixture/.orchard && ln -s ../etc/passwd /fixture/.orchard/enter && chown -R 1000 /fixture/.orchard");

        assertThat(rootDirs()).contains(".orchard");

        assertThat(sh("stat -c '%F %u %a' /v/rootfs/.orchard; ls -A /v/rootfs/.orchard"))
            .isEqualTo("directory 0 755\n");
    }

    @Test
    void anOrchardLinkInTheImageIsReplaced() throws Exception {
        sh("ln -s /tmp/outside /fixture/.orchard");

        assertThat(rootDirs()).contains(".orchard");

        assertThat(sh("stat -c '%F %u' /v/rootfs/.orchard; ls /tmp/outside")).isEqualTo("directory 0\nsecret\n");
    }

    @Test
    void mountSourcesAreSeededFromInsideTheImage() throws Exception {
        sh("""
            mkdir -p /fixture/tmp/outside /fixture/run /fixture/var /fixture/opt/real
            echo image >/fixture/tmp/outside/inside
            echo data >/fixture/run/data
            echo opt >/fixture/opt/real/opt
            ln -s / /fixture/x
            ln -s /tmp/outside /fixture/l
            ln -s /run /fixture/var/run
            ln -s ../../../../tmp/outside /fixture/var/up
            ln -s ../opt/real /fixture/var/relative
            """);

        Result result = unpack("dev", "dev", "/x/tmp/outside", "/l/", "/var/run", "/var/up", "/var/relative", "/x/new");

        assertThat(result.status()).as(result.err()).isZero();
        assertThat(sh("cd /v/mounts && ls 0 1 2 3 4 5"))
            .isEqualTo("0:\ninside\n\n1:\ninside\n\n2:\ndata\n\n3:\ninside\n\n4:\nopt\n\n5:\n");
    }

    @Test
    void aMountTargetWithDotDotIsRejected() throws Exception {
        Result result = unpack("dev", "dev", "/var/../../tmp/outside");

        assertThat(result.status()).isNotZero();
        assertThat(result.err()).contains("/var/../../tmp/outside");
    }

    @Test
    void aLoopOfLinksIsRejected() throws Exception {
        sh("ln -s /b /fixture/a && ln -s /a /fixture/b");

        assertThat(unpack("dev", "dev", "/a/c").status()).isNotZero();
    }

    @Test
    void theLastLinesOfPasswdAndGroupNeedNoNewline() throws Exception {
        sh("""
            printf 'last:x:2000:2000::/:/bin/sh' >>/fixture/etc/passwd
            printf 'tail:x:3000:' >>/fixture/etc/group
            """);

        Result result = unpack("last:tail", "last:tail");

        assertThat(result.status()).as(result.err()).isZero();
        assertThat(sh("stat -c '%u:%g' /v/workspace/file")).isEqualTo("2000:3000\n");
    }

    @Test
    void passwdIsReadFromTheImageWhereverItLinks() throws Exception {
        sh("""
            mkdir -p /fixture/usr/lib
            printf 'only:x:4000:4000::/:/bin/sh\\n' >/fixture/usr/lib/orchard-passwd
            ln -sf /usr/lib/orchard-passwd /fixture/etc/passwd
            """);

        Result result = unpack("only", "only");

        assertThat(result.status()).as(result.err()).isZero();
        assertThat(sh("stat -c '%u' /v/workspace/file")).isEqualTo("4000\n");
    }

    @Test
    void aNameWithAControlCharacterIsLeftOut() throws Exception {
        sh("mkdir \"/fixture/$(printf 'a\\nb')\" \"/fixture/$(printf 'c\\td')\" /fixture/e:f '/fixture/g \"h'");

        assertThat(rootDirs()).containsExactlyInAnyOrder("etc", ".orchard", "g \"h");
    }

    @Test
    void topLevelLinksStayInsideTheVolume() throws Exception {
        sh("""
            mkdir -p /fixture/usr/bin /fixture/tmp/outside
            ln -s usr/bin /fixture/bin
            ln -s /usr/bin /fixture/absolute
            ln -s ../../etc /fixture/escaping
            ln -s usr/../../../etc /fixture/escaping-later
            ln -s /tmp/outside /fixture/usr/indirect
            ln -s usr/indirect /fixture/through
            ln -s / /fixture/root-itself
            ln -s /nowhere /fixture/dangling
            """);

        assertThat(rootDirs())
            .containsExactlyInAnyOrder("etc", "usr", "tmp", ".orchard", "bin", "absolute", "through");
        assertThat(sh("cd /v/rootfs && for l in bin absolute through; do realpath $l; done"))
            .isEqualTo("/v/rootfs/usr/bin\n/v/rootfs/usr/bin\n/v/rootfs/tmp/outside\n");
    }

    /** Archives the build pod would never write, but which a compromised one could. */
    @Test
    void aHostileWorkspaceArchiveWritesNothingOutsideTheWorkspace() throws Exception {
        List<String> archives = List.of(
            // a member above the workspace
            "cd /tmp/ws && echo x >../escaped && tar -P -cf $a ../escaped && rm ../escaped",
            // an absolute member
            "echo x >/tmp/outside/absolute && tar -P -cf $a /tmp/outside/absolute && rm /tmp/outside/absolute",
            // an absolute link, then a file through it
            "cd /tmp/ws && ln -s /tmp/outside s && echo x >f && tar -cf $a s && tar -rf $a --transform 's,^f$,s/through,' f",
            // a relative link into the image, then a file through it
            "cd /tmp/ws && ln -s ../rootfs/etc s && echo x >f && tar -cf $a s && tar -rf $a --transform 's,^f$,s/through,' f",
            // links that must not be followed when ownership is handed over
            "cd /tmp/ws && ln -s /tmp/outside/secret a && ln -s ../rootfs/etc/passwd b && tar -cf $a a b");
        for (String archive : archives) {
            freshFixture();
            sh("a=/tmp/orchard/workspace.tar; " + archive);

            unpack("dev", "dev");

            assertThat(sh("""
                ls -A /tmp/outside
                stat -c %u /tmp/outside/secret
                ls -d /tmp/escaped /v/escaped /v/rootfs/etc/through 2>/dev/null || true
                stat -c %u /v/rootfs/etc/passwd 2>/dev/null || true
                """)).as(archive).matches("secret\n0\n(0\n)?");
        }
    }

    /** As docker does: a number needs no entry, and then runs in group 0 with {@code /} as its home. */
    @Test
    void aNumericUserWithoutAnEntryIsGivenOne() throws Exception {
        sh("printf 'last:x:2000:2000::/:/bin/sh' >>/fixture/etc/passwd");

        Result result = unpack("1001", "1002:1000");

        assertThat(result.status()).as(result.err()).isZero();
        assertThat(sh("stat -c '%u:%g' /v/workspace/file")).isEqualTo("1001:0\n");
        assertThat(sh("grep -E '^(last|orchard)' /v/rootfs/etc/passwd")).isEqualTo(
            "last:x:2000:2000::/:/bin/sh\norchard-1001:*:1001:0::/:/bin/sh\n"
                + "orchard-1002:*:1002:1000::/:/bin/sh\n");
    }

    @Test
    void anImageWithoutPasswdGetsOneForANumericUser() throws Exception {
        sh("rm /fixture/etc/passwd");

        Result result = unpack("1001:1001", "1001:1001");

        assertThat(result.status()).as(result.err()).isZero();
        assertThat(sh("cat /v/rootfs/etc/passwd")).isEqualTo("orchard-1001:*:1001:1001::/:/bin/sh\n");
    }

    /** Absolute and climbing links of the image lead to places in the image, never outside it. */
    @Test
    void addingAUserWritesNothingOutsideTheImage() throws Exception {
        List<String> links = List.of(
            "ln -sf /tmp/outside/secret /fixture/etc/passwd",
            "ln -sf ../../../../tmp/outside/secret /fixture/etc/passwd",
            "rm -r /fixture/etc && ln -s /tmp/outside /fixture/etc");
        for (String link : links) {
            freshFixture();
            sh(link);

            Result result = unpack("1001:1001", "1001:1001");

            assertThat(result.status()).as(link + "\n" + result.err()).isZero();
            assertThat(sh("ls -A /tmp/outside; cat /tmp/outside/secret")).as(link).isEqualTo("secret\nsecret\n");
            assertThat(sh("cd /v/rootfs/tmp/outside && cat passwd secret 2>/dev/null || true")).as(link)
                .isEqualTo("orchard-1001:*:1001:1001::/:/bin/sh\n");
        }
    }

    @Test
    void anUnknownUserNameStillFails() throws Exception {
        assertThat(unpack("nobody-here", "dev").err()).contains("no user nobody-here");
    }
}
