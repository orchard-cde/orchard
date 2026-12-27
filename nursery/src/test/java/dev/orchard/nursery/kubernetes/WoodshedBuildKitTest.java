package dev.orchard.nursery.kubernetes;

import com.sun.net.httpserver.HttpServer;
import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.nursery.ProviderFactory;
import dev.orchard.nursery.woodshed.WoodshedDefaults;
import io.kubernetes.client.openapi.models.V1Container;
import io.kubernetes.client.openapi.models.V1EnvVar;
import io.kubernetes.client.openapi.models.V1Pod;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** What a plant pod's BuildKit is told about Woodshed. */
class WoodshedBuildKitTest {

    private static final PodPlot PLOT = new PodPlot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
        PlotState.GERMINATING, Instant.now(), null, Path.of("/w"), new ContainerSpec(2, 2048), null,
        "groves", "grove-x", 20);

    @TempDir
    Path directory;

    private static KubernetesConfig config(String url, String registries) {
        return new KubernetesConfig("groves", null, null, null, null, null, null, null, null, null, null, null,
            null, null, url, registries);
    }

    private static V1Container buildkitd(String url, String registries) {
        return GrovePodSpec.plantPod(PLOT, config(url, registries)).getSpec().getInitContainers().getFirst();
    }

    private static Map<String, String> env(V1Container container) {
        return container.getEnv().stream().collect(Collectors.toMap(V1EnvVar::getName, V1EnvVar::getValue));
    }

    @Test
    void withoutAUrlThePlantPodIsUnchanged() {
        V1Container buildkit = buildkitd(null, "quay.io");

        assertThat(buildkit.getCommand()).isNullOrEmpty();
        assertThat(buildkit.getEnv()).isNullOrEmpty();
        assertThat(buildkit.getArgs()).containsExactly("--addr", "unix:///shared/buildkitd.sock",
            "--oci-worker-no-process-sandbox");
    }

    @Test
    void everyRegistryIsMirroredAndAPlainHttpMirrorIsMarkedSo() {
        assertThat(env(buildkitd("http://woodshed:5050", null))).containsEntry("WOODSHED_URL", "http://woodshed:5050")
            .containsEntry("BUILDKITD_TOML", """
                [registry."docker.io"]
                  mirrors = ["woodshed:5050"]
                [registry."mcr.microsoft.com"]
                  mirrors = ["woodshed:5050"]
                [registry."ghcr.io"]
                  mirrors = ["woodshed:5050"]
                [registry."woodshed:5050"]
                  http = true
                """);
    }

    @Test
    void anHttpsMirrorIsNotMarkedPlainAndARegistryIsListedOnce() {
        // A repeated table, the mirror's own included, would stop buildkitd from starting.
        assertThat(env(buildkitd("https://cache.example", "quay.io,quay.io,cache.example")))
            .containsEntry("BUILDKITD_TOML", """
                [registry."quay.io"]
                  mirrors = ["cache.example"]
                """);
    }

    @Test
    void theRestOfThePlantPodIsUnchanged() {
        V1Pod with = GrovePodSpec.plantPod(PLOT, config("http://woodshed:5050", null));
        V1Container buildkit = with.getSpec().getInitContainers().getFirst();
        buildkit.command(new V1Container().getCommand()).env(new V1Container().getEnv());

        assertThat(with).isEqualTo(GrovePodSpec.plantPod(PLOT, config(null, null)));
    }

    @Test
    void theMirrorIsUsedWhenWoodshedAnswers() throws Exception {
        HttpServer woodshed = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        woodshed.createContext("/v2/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        woodshed.start();
        try {
            assertThat(started("http://127.0.0.1:" + woodshed.getAddress().getPort()))
                .containsSubsequence("--addr", "unix:///shared/buildkitd.sock", "--config");
        } finally {
            woodshed.stop(0);
        }
    }

    @Test
    void buildKitStartsWithoutTheMirrorWhenWoodshedRefusesOrNeverAnswers() throws Exception {
        // A listener that never accepts: the connection is made and nothing comes back.
        try (var hung = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            assertThat(started("http://127.0.0.1:" + hung.getLocalPort())).doesNotContain("--config")
                .contains("--addr");
        }
        assertThat(started("http://127.0.0.1:1")).doesNotContain("--config").contains("--addr");
    }

    /** The arguments the container's command starts BuildKit with, here replaced by a stand-in. */
    private List<String> started(String url) throws IOException, InterruptedException {
        V1Container buildkit = buildkitd(url, null);
        Path arguments = directory.resolve("arguments");
        Files.deleteIfExists(arguments);
        Path rootlesskit = directory.resolve("rootlesskit");
        Files.writeString(rootlesskit, "#!/bin/sh\nprintf '%s\\n' \"$@\" >" + arguments + "\n");
        rootlesskit.toFile().setExecutable(true);
        List<String> command = new ArrayList<>(buildkit.getCommand());
        command.addAll(buildkit.getArgs());
        var builder = new ProcessBuilder(command).inheritIO();
        builder.environment().putAll(env(buildkit));
        builder.environment().merge("PATH", directory.toString(), (path, first) -> first + ":" + path);
        Process process = builder.start();
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("started").isTrue();
        assertThat(process.exitValue()).isZero();
        return Files.readAllLines(arguments, StandardCharsets.UTF_8);
    }

    @Test
    void theFactoryFillsUnsetValuesFromTheDeployments() throws Exception {
        assertThat(built(null, null).woodshedUrl()).isEqualTo("http://deployed:5050");
        assertThat(built(null, null).woodshedRegistries()).isEqualTo("quay.io");
        assertThat(built("http://own:6000", "ghcr.io").woodshedUrl()).isEqualTo("http://own:6000");
        assertThat(built("http://own:6000", "ghcr.io").woodshedRegistries()).isEqualTo("ghcr.io");
    }

    private KubernetesConfig built(String url, String registries) throws Exception {
        Path kubeconfig = Files.writeString(directory.resolve("kubeconfig"), """
            apiVersion: v1
            kind: Config
            clusters: [{name: c, cluster: {server: "http://127.0.0.1:1"}}]
            users: [{name: u, user: {}}]
            contexts: [{name: c, context: {cluster: c, user: u}}]
            current-context: c
            """);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("namespace", "groves");
        config.put("kubeconfig", kubeconfig.toString());
        config.put("woodshedUrl", url);
        config.put("woodshedRegistries", registries);
        var factory = new ProviderFactory(new FruitGrower(), new DevcontainerCliConfig("0.87.0", 0, 0),
            new WoodshedDefaults("http://deployed:5050", "quay.io"));
        try (var provider = (KubernetesGroveProvider) factory.build(
                ProviderInstance.create("k", ProviderType.KUBERNETES, config))) {
            return provider.config();
        }
    }
}
