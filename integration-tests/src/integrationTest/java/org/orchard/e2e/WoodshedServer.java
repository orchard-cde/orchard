package org.orchard.e2e;

import org.orchard.woodshed.WoodshedApplication;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** A real Woodshed on a loopback port, with its own cache and an access log. */
final class WoodshedServer implements AutoCloseable {

    private final ConfigurableApplicationContext context;
    private final Path accessLog;

    private WoodshedServer(ConfigurableApplicationContext context, Path accessLog) {
        this.context = context;
        this.accessLog = accessLog;
    }

    static WoodshedServer start(Path directory) {
        return start(directory, 0);
    }

    /** {@code port} 0 is any free one. */
    static WoodshedServer start(Path directory, int port) {
        // Trellis's application.yml shadows Woodshed's on this classpath, so nothing is left to it,
        // and its database and security auto-configuration must not apply to Woodshed.
        var context = new SpringApplicationBuilder(WoodshedApplication.class).run(
            "--server.address=127.0.0.1",
            "--server.port=" + port,
            "--spring.threads.virtual.enabled=true",
            "--orchard.woodshed.storage.file.base-path=" + directory.resolve("cache"),
            "--orchard.woodshed.upstreams.[docker.io].url=https://registry-1.docker.io",
            "--orchard.woodshed.upstreams.[mcr.microsoft.com].url=https://mcr.microsoft.com",
            "--orchard.woodshed.upstreams.[ghcr.io].url=https://ghcr.io",
            "--orchard.woodshed.connect-timeout=5s",
            "--orchard.woodshed.idle-read-timeout=30s",
            "--server.tomcat.accesslog.enabled=true",
            "--server.tomcat.accesslog.buffered=false",
            "--server.tomcat.accesslog.directory=" + directory,
            "--server.tomcat.accesslog.prefix=access",
            "--server.tomcat.accesslog.suffix=.log",
            "--server.tomcat.accesslog.file-date-format=",
            "--server.tomcat.accesslog.rotate=false",
            "--server.tomcat.accesslog.pattern=%r %s %b \"%{User-Agent}i\"",
            "--spring.autoconfigure.exclude="
                + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration,"
                + "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration,"
                + "org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration,"
                + "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration,"
                + "org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration");
        return new WoodshedServer(context, directory.resolve("access.log"));
    }

    int port() {
        return Integer.parseInt(context.getEnvironment().getProperty("local.server.port"));
    }

    /** {@code woodshed.bytes.served} for one source, {@code upstream} or {@code cache}, over all registries. */
    long bytesServed(String source) {
        return (long) context.getBean(MeterRegistry.class).find("woodshed.bytes.served").tag("source", source)
            .counters().stream().mapToDouble(Counter::count).sum();
    }

    long bytesServed() {
        return bytesServed("upstream") + bytesServed("cache");
    }

    List<String> accessLog() {
        try {
            return Files.exists(accessLog) ? Files.readAllLines(accessLog) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        context.close();
    }
}
