package dev.orchard.trowel.command;

import dev.orchard.trowel.Trowel;
import dev.orchard.trowel.config.ConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** The cultivator id comes from {@code trowel login}; users never supply it. */
class ConfigCultivatorTest {

    @TempDir
    Path home;

    private String originalHome;

    @BeforeEach
    void isolateHome() {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
    }

    @AfterEach
    void restoreHome() {
        System.setProperty("user.home", originalHome);
    }

    private static int run(String... args) {
        return Trowel.createCommandLine().execute(args);
    }

    @Test
    void initWritesNoCultivator() throws IOException {
        assertThat(run("config", "init")).isZero();

        assertThat(Files.readString(ConfigLoader.tomlFile())).doesNotContain("cultivator");
    }

    @Test
    void targetAddNeedsOnlyAServer() {
        run("config", "init");

        assertThat(run("config", "target", "add", "staging", "--server", "https://staging.example.com"))
            .isZero();
        assertThat(ConfigLoader.load().targets().get("staging").cultivator()).isNull();
    }

    @Test
    void cultivatorOptionsAreRejected() {
        run("config", "init");

        assertThat(run("--cultivator", "some-id", "config", "show")).isEqualTo(2);
        assertThat(run("config", "set", "--cultivator", "some-id")).isEqualTo(2);
    }
}
