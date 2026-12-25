package dev.orchard.nursery.kubernetes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ComposeServiceTest {

    private static final Path ROOT = Path.of("/w/main");

    /** Output recorded from {@code docker compose config} 2.40.3. */
    private static String resource(String name) throws IOException {
        try (InputStream in = ComposeServiceTest.class.getResourceAsStream("/kubernetes/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void readsTheServicesBuildWithItsDollarsAsWritten() throws IOException {
        ComposeService service = ComposeService.read(resource("compose-config.json"), "app").orElseThrow();

        assertThat(service.image()).isNull();
        assertThat(service.build()).isEqualTo(new ComposeService.Build("/w/main", "docker/Dockerfile", null,
            Map.of("DEFAULTED", "fallback", "DOLLARS", "$HOME and ${x}", "FROM_DOTENV", "from dotenv",
                "HOSTVAR", "/usr/bin:/bin", "INHERITED", "yes", "SET_HERE", "overridden"), "dev"));
        assertThat(service.build().isWithin(ROOT)).isTrue();
    }

    @Test
    void readsAnImageAndAnInlineDockerfile() throws IOException {
        ComposeService service = ComposeService.read(resource("compose-config-remote.json"), "app").orElseThrow();

        assertThat(service.image()).isEqualTo("tag${x}");
        assertThat(service.build().dockerfileInline()).isEqualTo("FROM scratch\nENV A=$B\n");
        assertThat(service.build().args()).isEmpty();
        // Its context is not a directory.
        assertThat(service.build().isWithin(ROOT)).isFalse();
    }

    @Test
    void aServiceTheOutputDoesNotHaveIsNotRead() throws IOException {
        assertThat(ComposeService.read(resource("compose-config.json"), "cache")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
        "/w/main,      null,               null, true",
        "/w/main/sub,  ../Dockerfile,      null, true",
        "/,            null,               null, false",
        "/w/mainly,    null,               null, false",
        "/w/main/..,   null,               null, false",
        "/w/main,      /etc/Dockerfile,    null, false",
        "/w/main,      ../Dockerfile,      null, false",
        "/w/main,      ../Dockerfile,      FROM x, true",
        "git@host:a/b, null,               null, false",
    })
    void aBuildStaysInsideTheWorkspace(String context, String dockerfile, String inline, boolean within) {
        assertThat(new ComposeService.Build(context, dockerfile, inline, null, null).isWithin(ROOT)).isEqualTo(within);
    }
}
