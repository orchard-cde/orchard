package dev.orchard.e2e;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.orchard.nursery.qemu.WoodshedMirrorFiles;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A real Docker engine (privileged dind) configured with the files cloud-init writes, pulling through
 * Woodshed or through a broken mirror.
 */
class WoodshedDockerPullIT {

    private static final String IMAGE = "alpine:3.20";
    private static final String HOST = "host.testcontainers.internal";
    private static final int LAYER_SIZE = 100_000;

    private enum Fault { STOPPED, ERROR_500, ABORT_THEN_500 }

    @TempDir
    Path directory;

    @BeforeAll
    static void requireEngine() {
        assumeTrue(Boolean.getBoolean(ContainerPrerequisiteExtension.REQUIRE_CONTAINER_PROPERTY)
            || DockerClientFactory.instance().isDockerAvailable(), "no container engine");
    }

    @Test
    void multiArchImage_pullsThroughWoodshed() throws Exception {
        try (var woodshed = WoodshedServer.start(directory); var docker = dockerMirroring(woodshed.port())) {
            assertThat(woodshed.bytesServed()).as("control: nothing served before the pull").isZero();

            assertPulls(docker);

            assertThat(woodshed.bytesServed()).isPositive();
        }
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void brokenMirror_pullStillSucceeds(Fault fault) throws Exception {
        try (var woodshed = WoodshedServer.start(directory); var mirror = new FaultyMirror(woodshed.port(), fault)) {
            int port = mirror.port();
            if (fault == Fault.STOPPED) {
                mirror.close();
            }
            try (var docker = dockerMirroring(port)) {
                assertPulls(docker);

                if (fault == Fault.STOPPED) {
                    assertThat(docker.getLogs()).as("the engine tried the mirror").contains("trying next host");
                } else {
                    assertThat(mirror.faults).as("the fault was actually injected").hasPositiveValue();
                }
            }
        }
    }

    /** Whether the first pull survives this is Docker's business; a retry has to. */
    @Test
    void wrongBytesThen500_retrySucceeds() throws Exception {
        try (var woodshed = WoodshedServer.start(directory);
             var mirror = new FaultyMirror(woodshed.port(), null);
             var docker = dockerMirroring(mirror.port())) {
            ExecResult first = docker.execInContainer("timeout", "120", "docker", "pull", IMAGE);
            System.err.println("[woodshed-e2e] wrong bytes then 500: first pull exit=" + first.getExitCode()
                + " " + first.getStderr().strip());

            assertPulls(docker);

            assertThat(mirror.faults).as("the fault was actually injected").hasPositiveValue();
        }
    }

    private static void assertPulls(GenericContainer<?> docker) throws Exception {
        ExecResult pull = docker.execInContainer("timeout", "120", "docker", "pull", IMAGE);
        assertThat(pull.getExitCode()).as("docker pull: %s", pull.getStderr()).isZero();
    }

    private static GenericContainer<?> dockerMirroring(int hostPort) {
        Testcontainers.exposeHostPorts(hostPort);
        var docker = new GenericContainer<>("docker:29-dind")
            .withPrivilegedMode(true)
            .withEnv("DOCKER_TLS_CERTDIR", "")
            .withAccessToHost(true)
            .waitingFor(Wait.forSuccessfulCommand("docker info").withStartupTimeout(Duration.ofMinutes(2)));
        Map<String, List<Map<String, String>>> cloudInit =
            new Yaml().load(WoodshedMirrorFiles.writeFiles("http://" + HOST + ":" + hostPort, "docker.io"));
        for (Map<String, String> file : cloudInit.get("write_files")) {
            docker.withCopyToContainer(Transferable.of(file.get("content")), file.get("path"));
        }
        docker.start();
        return docker;
    }

    /**
     * Forwards to Woodshed until its fault applies. A null fault serves one corrupted layer and answers
     * 500 from then on.
     */
    private static final class FaultyMirror implements AutoCloseable {

        final AtomicInteger faults = new AtomicInteger();
        private final AtomicBoolean broken = new AtomicBoolean();
        private final HttpClient client = HttpClient.newHttpClient();
        private final HttpServer server;
        private final int woodshed;
        private final Fault fault;

        FaultyMirror(int woodshed, Fault fault) throws IOException {
            this.woodshed = woodshed;
            this.fault = fault;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", this::handle);
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (fault == Fault.ERROR_500 || broken.get()) {
                    faults.incrementAndGet();
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                var request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + woodshed + exchange.getRequestURI()))
                    .method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.noBody());
                exchange.getRequestHeaders().getOrDefault("Accept", List.of())
                    .forEach(accept -> request.header("Accept", accept));
                HttpResponse<byte[]> response;
                try {
                    response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                response.headers().map().forEach((name, values) -> {
                    if (name.equalsIgnoreCase("Content-Type") || name.equalsIgnoreCase("Docker-Content-Digest")) {
                        exchange.getResponseHeaders().put(name, values);
                    }
                });
                byte[] body = response.body();
                if (exchange.getRequestMethod().equals("HEAD")) {
                    response.headers().firstValue("Content-Length")
                        .ifPresent(length -> exchange.getResponseHeaders().set("Content-Length", length));
                    exchange.sendResponseHeaders(response.statusCode(), -1);
                    return;
                }
                boolean layer = exchange.getRequestURI().getPath().contains("/blobs/") && body.length > LAYER_SIZE;
                exchange.sendResponseHeaders(response.statusCode(), body.length == 0 ? -1 : body.length);
                OutputStream out = exchange.getResponseBody();
                if (layer && broken.compareAndSet(false, true)) {
                    faults.incrementAndGet();
                    if (fault == Fault.ABORT_THEN_500) {
                        // Closing short of the declared length cuts the connection.
                        out.write(body, 0, body.length / 2);
                        out.flush();
                        return;
                    }
                    for (int i = 0; i < body.length; i++) {
                        body[i] = (byte) ~body[i];
                    }
                }
                out.write(body);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
