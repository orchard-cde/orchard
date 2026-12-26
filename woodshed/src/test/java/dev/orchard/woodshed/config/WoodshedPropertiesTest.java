package dev.orchard.woodshed.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class WoodshedPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(WoodshedProperties.class)
    static class Binding {
    }

    // Binds the shipped application.yml without creating the stores, so nothing touches ~/.orchard.
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Binding.class);

    @Test
    void shippedUpstreamsKeepTheDotsInTheirNames() {
        runner.run(context -> {
            var upstreams = context.getBean(WoodshedProperties.class).upstreams();
            assertThat(upstreams).containsOnlyKeys("docker.io", "mcr.microsoft.com", "ghcr.io");
            assertThat(upstreams.get("docker.io").url()).isEqualTo(URI.create("https://registry-1.docker.io"));
            assertThat(upstreams.get("mcr.microsoft.com").url()).isEqualTo(URI.create("https://mcr.microsoft.com"));
            assertThat(upstreams.get("ghcr.io").url()).isEqualTo(URI.create("https://ghcr.io"));
        });
    }

    @Test
    void shippedDefaultsAreLoopbackWithBoundedTimeouts() {
        runner.run(context -> {
            var props = context.getBean(WoodshedProperties.class);
            assertThat(props.storage().type()).isEqualTo(WoodshedProperties.StorageType.FILE);
            assertThat(props.storage().file().basePath())
                    .isEqualTo(Path.of(System.getProperty("user.home"), ".orchard", "woodshed"));
            assertThat(props.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
            assertThat(props.idleReadTimeout()).isEqualTo(Duration.ofSeconds(30));
            var environment = context.getEnvironment();
            assertThat(environment.getProperty("server.address")).isEqualTo("127.0.0.1");
            assertThat(environment.getProperty("server.port")).isEqualTo("5050");
        });
    }

    @Test
    void storageTypeWithNoImplementationFailsStartup() {
        runner.withPropertyValues("orchard.woodshed.storage.type=s3").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("s3");
        });
    }
}
