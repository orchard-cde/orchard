package org.orchard.woodshed.config;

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

    @Test
    void cacheSizeDefaultsAndCanBeTuned() {
        runner.run(context -> {
            var props = context.getBean(WoodshedProperties.class);
            assertThat(props.cacheEntries()).isEqualTo(256);
        });
        runner.withPropertyValues("orchard.woodshed.cache-entries=64").run(context -> {
            assertThat(context.getBean(WoodshedProperties.class).cacheEntries()).isEqualTo(64);
        });
    }

    @Test
    void tokenLimitsDefaultAndCanBeTuned() {
        runner.run(context -> {
            var props = context.getBean(WoodshedProperties.class);
            assertThat(props.tokenDefaultLifetime()).isEqualTo(Duration.ofSeconds(60));
            assertThat(props.tokenMaxLifetime()).isEqualTo(Duration.ofHours(24));
            assertThat(props.tokenMaxSize().toBytes()).isEqualTo(1024 * 1024);
        });
        runner.withPropertyValues("orchard.woodshed.token-default-lifetime=30s",
                "orchard.woodshed.token-max-lifetime=2h", "orchard.woodshed.token-max-size=64KB").run(context -> {
            var props = context.getBean(WoodshedProperties.class);
            assertThat(props.tokenDefaultLifetime()).isEqualTo(Duration.ofSeconds(30));
            assertThat(props.tokenMaxLifetime()).isEqualTo(Duration.ofHours(2));
            assertThat(props.tokenMaxSize().toBytes()).isEqualTo(64 * 1024);
        });
    }

    @Test
    void blobLimitsDefaultAndCanBeTuned() {
        runner.run(context -> {
            var props = context.getBean(WoodshedProperties.class);
            assertThat(props.minFreeSpace().toBytes()).isEqualTo(1024L * 1024 * 1024);
            assertThat(props.abortWindow()).isEqualTo(Duration.ofSeconds(60));
            assertThat(props.writeFailureEntries()).isEqualTo(1024);
            assertThat(props.writeFailureWindow()).isEqualTo(Duration.ofHours(1));
            assertThat(props.minimumProgress().toBytes()).isEqualTo(64 * 1024);
            assertThat(props.holdBack().toBytes()).isEqualTo(64 * 1024);
            assertThat(props.chunkSize().toBytes()).isEqualTo(64 * 1024);
        });
        runner.withPropertyValues("orchard.woodshed.min-free-space=0", "orchard.woodshed.abort-window=5s",
                "orchard.woodshed.write-failure-entries=8", "orchard.woodshed.write-failure-window=10m",
                "orchard.woodshed.minimum-progress=1KB", "orchard.woodshed.hold-back=16KB",
                "orchard.woodshed.chunk-size=8KB").run(context -> {
            var props = context.getBean(WoodshedProperties.class);
            assertThat(props.minFreeSpace().toBytes()).isZero();
            assertThat(props.abortWindow()).isEqualTo(Duration.ofSeconds(5));
            assertThat(props.writeFailureEntries()).isEqualTo(8);
            assertThat(props.writeFailureWindow()).isEqualTo(Duration.ofMinutes(10));
            assertThat(props.minimumProgress().toBytes()).isEqualTo(1024);
            assertThat(props.holdBack().toBytes()).isEqualTo(16 * 1024);
            assertThat(props.chunkSize().toBytes()).isEqualTo(8 * 1024);
        });
    }

    @Test
    void invalidBlobLimitsFailStartup() {
        runner.withPropertyValues("orchard.woodshed.abort-window=0s").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("abort-window");
        });
        runner.withPropertyValues("orchard.woodshed.write-failure-entries=0").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("write-failure-entries");
        });
        runner.withPropertyValues("orchard.woodshed.minimum-progress=0B").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("minimum-progress");
        });
        runner.withPropertyValues("orchard.woodshed.hold-back=0B").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("hold-back");
        });
        runner.withPropertyValues("orchard.woodshed.chunk-size=0B").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("chunk-size");
        });
    }

    @Test
    void nonPositiveTokenLimitsFailStartup() {
        runner.withPropertyValues("orchard.woodshed.token-max-lifetime=0s").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("token-max-lifetime");
        });
        runner.withPropertyValues("orchard.woodshed.token-default-lifetime=-1s").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("token-default-lifetime");
        });
        runner.withPropertyValues("orchard.woodshed.token-max-size=0B").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("token-max-size");
        });
    }

    @Test
    void emptyCacheFailsStartup() {
        runner.withPropertyValues("orchard.woodshed.cache-entries=0").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("cache-entries");
        });
    }
}
