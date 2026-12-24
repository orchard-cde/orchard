package dev.orchard.harvest;

import dev.orchard.harvest.ComposeParser.Service;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ComposeParserTest {

    private static final Path DIR = Path.of("/ws/.devcontainer");

    private final Map<Path, String> files = new LinkedHashMap<>();

    private Service read(String... names) {
        return ComposeParser.service(Arrays.stream(names).map(DIR::resolve).toList(), "app", Path.of("/ws"),
            path -> Optional.ofNullable(files.get(path)));
    }

    private void file(String name, String content) {
        files.put(DIR.resolve(name).normalize(), content);
    }

    @Test
    void readsTheServicesImageAndNamesEverythingElse() {
        file("compose.yml", """
            version: "3.8"
            services:
              app:
                image: alpine:3
                volumes: ["..:/workspace"]
                command: sleep infinity
              db:
                image: postgres
            volumes: {data: {}}
            x-anything: 1
            """);

        Service service = read("compose.yml");

        assertThat(service.image()).isEqualTo("alpine:3");
        assertThat(service.build()).isNull();
        assertThat(service.ignored()).containsExactly("compose service db",
            "compose keys of service app: volumes, command", "compose top-level keys: volumes");
    }

    @Test
    void resolvesTheBuildAgainstTheFirstFilesDirectory() {
        file("compose.yml", """
            services:
              app:
                image: tag
                build:
                  context: ..
                  dockerfile: .devcontainer/Dockerfile
                  target: dev
                  args:
                    A: 1
                    B: two
                    UNSET:
                  secrets: [s]
            """);

        Service service = read("compose.yml");

        assertThat(service.build().context()).isEqualTo(Path.of("/ws"));
        assertThat(service.build().dockerfile()).isEqualTo(Path.of("/ws/.devcontainer/Dockerfile"));
        assertThat(service.build().target()).isEqualTo("dev");
        assertThat(service.build().args()).containsExactly(Map.entry("A", "1"), Map.entry("B", "two"));
        assertThat(service.ignored()).containsExactly("compose keys of service app: build.secrets");
    }

    @Test
    void theShortFormOfBuildIsItsContext() {
        file("compose.yml", "services: {app: {build: .}}");

        assertThat(read("compose.yml").build().context()).isEqualTo(DIR);
        assertThat(read("compose.yml").build().dockerfile()).isEqualTo(DIR.resolve("Dockerfile"));
    }

    @Test
    void laterFilesOverrideAndAddToEarlierOnes() {
        file("compose.yml", """
            x-build: &build
              context: ..
              args: [A=1, B=1]
            services:
              app:
                build:
                  <<: *build
            """);
        file("sub/override.yml", """
            services:
              app:
                build:
                  dockerfile: Other
                  args: {B: "2"}
              extra: {image: x}
            """);

        Service service = read("compose.yml", "sub/override.yml");

        assertThat(service.build().context()).isEqualTo(Path.of("/ws"));
        assertThat(service.build().dockerfile()).isEqualTo(Path.of("/ws/Other"));
        assertThat(service.build().args()).containsExactly(Map.entry("A", "1"), Map.entry("B", "2"));
        assertThat(service.ignored()).containsExactly("compose service extra");
    }

    @Test
    void followsExtendsAndIncludeRelativeToTheirOwnFiles() {
        file("compose.yml", """
            include: [inc/more.yml]
            services:
              app:
                extends: {file: ../base/base.yml, service: base}
            """);
        files.put(Path.of("/ws/base/base.yml"), """
            services:
              base:
                extends: root
              root:
                build: {context: ctx}
            """);
        file("inc/more.yml", "services: {app: {build: {target: t}}, side: {image: x}}");

        Service service = read("compose.yml");

        assertThat(service.build().context()).isEqualTo(Path.of("/ws/base/ctx"));
        assertThat(service.build().target()).isEqualTo("t");
        assertThat(service.ignored()).containsExactly("compose service side");
    }

    /** A pod grove has no host environment, so only the .env file beside the project sets variables. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "a:${TAG}              | a:1.2",
        "a:$TAG                | a:1.2",
        "a:${NOPE:-d}          | a:d",
        "a:${NOPE-d}           | a:d",
        "a:${EMPTY:-d}         | a:d",
        "a:${EMPTY-d}          | a:",
        "a:${NOPE:-${TAG}}     | a:1.2",
        "a:${TAG:+alt}         | a:alt",
        "a:${NOPE+alt}         | a:",
        "a:${NOPE:?required}   | a:",
        "a:$$TAG               | a:$TAG",
    })
    void interpolates(String written, String read) {
        file(".env", "# comment\nTAG=\"1.2\"\nexport EMPTY=\n");
        file("compose.yml", "services: {app: {image: \"" + written + "\"}}");

        assertThat(read("compose.yml").image()).isEqualTo(read);
    }

    @Test
    void readsTheOverrideTagsOfCompose() {
        file("compose.yml", """
            services:
              app:
                image: a
                ports: !reset []
                environment: !override {A: 1}
            """);

        assertThat(read("compose.yml").image()).isEqualTo("a");
    }

    @Test
    void keepsAnInlineDockerfile() {
        file("compose.yml", """
            services:
              app:
                build:
                  dockerfile_inline: |
                    FROM alpine
            """);

        assertThat(read("compose.yml").build().inline()).isEqualTo("FROM alpine\n");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "services: {app: {command: x}}                  | neither image nor build",
        "services: {other: {image: x}}                  | no service app",
        "services: {app: {extends: app}}                | extends itself",
        "services: [                                    | cannot be read",
        "services: {app: {build: 'https://e.invalid/r'}} | neither image nor build",
    })
    void aBrokenProjectIsNamed(String content, String message) {
        file("compose.yml", content);

        assertThatThrownBy(() -> read("compose.yml")).hasMessageContaining(message);
    }

    @Test
    void aMissingFileIsNamed() {
        assertThatThrownBy(() -> read("absent.yml")).hasMessageContaining("absent.yml");
    }

    @Test
    void theSingleContainerConfigKeepsEverythingButCompose() {
        file("compose.yml", "services: {app: {build: {context: .., dockerfile: docker/Dockerfile, args: {A: x}}}}");
        Service service = read("compose.yml");

        JsonNode config = JsonMapper.shared().readTree(ComposeParser.singleContainerConfig("""
            // a comment
            {"dockerComposeFile": "compose.yml", "service": "app", "runServices": ["db"],
             "features": {"./f": {}}, "remoteUser": "dev", "image": "ignored",}
            """, service, DIR, service.build().dockerfile()));

        assertThat(config).isEqualTo(JsonMapper.shared().readTree("""
            {"features": {"./f": {}}, "remoteUser": "dev",
             "build": {"context": "..", "dockerfile": "../docker/Dockerfile", "args": {"A": "x"}}}
            """));
    }

    @Test
    void theSingleContainerConfigOfAnImageServiceNamesIt() {
        file("compose.yml", "services: {app: {image: alpine}}");

        String config = ComposeParser.singleContainerConfig(
            "{\"dockerComposeFile\": [\"compose.yml\"], \"service\": \"app\"}", read("compose.yml"), DIR, null);

        assertThat(JsonMapper.shared().readTree(config))
            .isEqualTo(JsonMapper.shared().readTree("{\"image\":\"alpine\"}"));
    }

    @Test
    @Timeout(10)
    void anIncludeCycleIsReadOnce() {
        file("compose.yml", "include: [other.yml, compose.yml]\nservices: {app: {image: a}}");
        file("other.yml", "include: [compose.yml]");

        assertThat(read("compose.yml").image()).isEqualTo("a");
    }

    /** As many distinct files as the reader is asked for, as a link to the directory itself gives. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "include: [deeper/compose.yml]",
        "services: {app: {extends: {file: deeper/compose.yml, service: app}}}",
    })
    @Timeout(10)
    void anEndlessChainOfFilesIsRefused(String content) {
        assertThatThrownBy(() -> ComposeParser.service(List.of(DIR.resolve("compose.yml")), "app", Path.of("/ws"),
            path -> Optional.of(content)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("too many");
    }

    @Test
    @Timeout(10)
    void aLongChainOfExtendsInOneFileIsRefused() {
        StringBuilder services = new StringBuilder("services:\n  app: {extends: s0}\n");
        for (int i = 0; i < 20_000; i++) {
            services.append("  s").append(i).append(": {extends: s").append(i + 1).append("}\n");
        }
        file("compose.yml", services.toString());

        assertThatThrownBy(() -> read("compose.yml"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("too many");
    }

    @Test
    @Timeout(10)
    void repeatedVariablesDoNotExpandWithoutBound() {
        file(".env", "A=" + "x".repeat(100_000));
        file("compose.yml", "services: {app: {image: '" + "${A}".repeat(100_000) + "'}}");

        assertThatThrownBy(() -> read("compose.yml"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("too long");
    }

    @Test
    @Timeout(10)
    void repeatedAliasesDoNotExpandWithoutBound() {
        StringBuilder content = new StringBuilder("x-a: &a '" + "x".repeat(100_000) + "'\n"
            + "services:\n  app:\n    build:\n      args:\n");
        for (int i = 0; i < 20_000; i++) {
            content.append("        A").append(i).append(": *a\n");
        }
        file("compose.yml", content.toString());

        assertThatThrownBy(() -> read("compose.yml"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("too long");
    }

    @Test
    void deeplyNestedDefaultsAreRefused() {
        file("compose.yml", "services: {app: {image: '" + "${A:-".repeat(20_000) + "x" + "}".repeat(20_000) + "'}}");

        assertThatThrownBy(() -> read("compose.yml"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nested");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "services: {app: {image: [*a, *a]}}",
        "services: {app: {image: x, build: {context: [*a]}}}",
        "services: {app: {image: x, build: {args: {A: [*a]}}}}",
        "services: {app: {image: x, build: {args: [[*a]]}}}",
        "services: {app: {image: x, extends: {service: [*a]}}}",
        "include: [[*a]]",
        "include: [{path: x.yml, project_directory: [*a]}]",
        "services: {? [*a] : {image: x}}",
    })
    void aCollectionWhereAValueBelongsIsRefused(String content) {
        file("compose.yml", "x-a: &a x\n" + content);

        assertThatThrownBy(() -> read("compose.yml"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("single value");
    }

    @Test
    void pathsOutsideTheWorkspaceAreIgnored() {
        files.put(Path.of("/etc/base.yml"), "services: {app: {image: outside}}");
        file("compose.yml", """
            include: [/etc/base.yml]
            services:
              app:
                extends: {file: ../../outside.yml, service: x}
                build:
                  context: /
                  dockerfile: ../../Dockerfile
            """);

        Service service = read("compose.yml");

        assertThat(service.build().context()).isEqualTo(DIR);
        assertThat(service.build().dockerfile()).isEqualTo(DIR.resolve("Dockerfile"));
        assertThat(service.image()).isNull();
        assertThat(service.ignored()).containsExactlyInAnyOrder(
            "compose file /etc/base.yml (outside the workspace)",
            "compose file /outside.yml (outside the workspace)",
            "compose build context / (outside the workspace)",
            "compose dockerfile /Dockerfile (outside the workspace)");
    }

    /** What is named goes to the log, and a name can be as long as its file and repeat for every key. */
    @Test
    @Timeout(10)
    void whatIsIgnoredIsNamedBriefly() {
        String name = "s".repeat(100_000);
        StringBuilder content = new StringBuilder("services:\n  ? " + name + "\n  :\n    image: a\n");
        for (int i = 0; i < 1_000; i++) {
            content.append("    k").append(i).append(": x\n");
        }
        content.append("    ? ").append("k".repeat(100_000)).append("\n    : x\n");
        for (int i = 0; i < 1_000; i++) {
            content.append("  other").append(i).append(": {}\n");
        }
        for (int i = 0; i < 1_000; i++) {
            content.append("top").append(i).append(": x\n");
        }
        content.append("include: [").append("/out/a, ".repeat(1));
        for (int i = 0; i < 1_000; i++) {
            content.append("/out/").append(i).append(", ");
        }
        content.append("]\n");
        file("compose.yml", content.toString());

        Service service = ComposeParser.service(List.of(DIR.resolve("compose.yml")), name, Path.of("/ws"),
            path -> Optional.ofNullable(files.get(path)));

        assertThat(String.join("\n", service.ignored())).hasSizeLessThan(5_000)
            .contains("k0, k1, ", "(and 981 more)", "980 more compose services", "compose top-level keys: top0, ",
                "compose file /out/a (outside the workspace)", "981 more compose paths outside the workspace");
    }

    @Test
    void anErrorNamesALongServiceBriefly() {
        file("compose.yml", "services: {}");

        assertThatThrownBy(() -> ComposeParser.service(List.of(DIR.resolve("compose.yml")), "s".repeat(100_000),
            Path.of("/ws"), path -> Optional.ofNullable(files.get(path))))
            .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThan(200));
    }

    /** As compose reads them. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '^', value = {
        "TAG=1.2 # pinned          ; 1.2",
        "TAG=1.2\t#pinned          ; 1.2",
        "TAG=1.2#3                 ; 1.2#3",
        "TAG= # nothing            ; ^^",
        "TAG=\"1.2 # kept\" # not  ; 1.2 # kept",
        "TAG='a # b'               ; a # b",
    })
    void stripsInlineCommentsFromTheEnvironmentFile(String line, String value) {
        file(".env", line.replace("\\t", "\t"));
        file("compose.yml", "services: {app: {image: 'a:${TAG}'}}");

        assertThat(read("compose.yml").image()).isEqualTo("a:" + value);
    }
}
