package dev.orchard.nursery;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class GroveHostImagePinTest {

    @Test
    void devcontainerCliVersion_inGroveHostImage_matchesConfiguration() throws IOException {
        String image = pinned("../grove-host/Dockerfile", "(?m)^ARG DEVCONTAINER_CLI_VERSION=(\\S+)$");
        String configured = pinned("../trellis/src/main/resources/application.yml",
            "(?m)^ +devcontainer-cli:\\R +version: (\\S+)$");

        assertThat(image).isEqualTo(configured);
    }

    private static String pinned(String file, String pattern) throws IOException {
        Matcher matcher = Pattern.compile(pattern).matcher(Files.readString(Path.of(file)));
        assertThat(matcher.find()).as("version pin in %s", file).isTrue();
        return matcher.group(1);
    }
}
