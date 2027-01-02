package org.orchard.nursery.woodshed;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class WoodshedCloudInitTest {

    private static final String URL = "http://10.0.2.2:5050";
    private static final String REGISTRIES = "docker.io,mcr.microsoft.com,ghcr.io";

    @Test
    void offWithoutUrl() {
        assertThat(WoodshedCloudInit.writeFiles(null, REGISTRIES)).isEmpty();
        assertThat(WoodshedCloudInit.bootCheck(null, REGISTRIES)).isEmpty();
    }

    @Test
    void writeFilesMatchesTheFilesProvenOnARealVm() {
        assertThat(WoodshedCloudInit.writeFiles(URL, REGISTRIES)).startsWith("write_files:\n").endsWith("\n");
        assertThat(files(URL, REGISTRIES)).containsExactly(
            Map.entry("/etc/docker/daemon.json", "{\"features\":{\"containerd-snapshotter\":true}}\n"),
            Map.entry("/etc/docker/certs.d/docker.io/hosts.toml", hostsToml("https://registry-1.docker.io")),
            Map.entry("/etc/docker/certs.d/mcr.microsoft.com/hosts.toml", hostsToml("https://mcr.microsoft.com")),
            Map.entry("/etc/docker/certs.d/ghcr.io/hosts.toml", hostsToml("https://ghcr.io")));
    }

    @Test
    void duplicatedRegistriesAreRenderedOnce() {
        String duplicated = "ghcr.io,true,ghcr.io,1,host:1,true";

        assertThat(files(URL, duplicated)).extracting(Map.Entry::getKey).containsExactly(
            "/etc/docker/daemon.json",
            "/etc/docker/certs.d/ghcr.io/hosts.toml",
            "/etc/docker/certs.d/true/hosts.toml",
            "/etc/docker/certs.d/1/hosts.toml",
            "/etc/docker/certs.d/host:1/hosts.toml");
        assertThat(command(URL, duplicated)).containsOnlyOnce("certs.d/ghcr.io/").containsOnlyOnce("certs.d/true/");
    }

    @Test
    void bootCheckIsBoundedAndNamesExactlyTheConfiguredFiles() {
        assertThat(command(URL, "docker.io,ghcr.io")).isEqualTo(
            "curl -fsS --max-time 5 -o /dev/null 'http://10.0.2.2:5050/v2/'"
                + " || rm -f '/etc/docker/certs.d/docker.io/hosts.toml' '/etc/docker/certs.d/ghcr.io/hosts.toml'"
                + " || true");
    }

    @Test
    void bootCheckKeepsTheFilesWhenWoodshedAnswers(@TempDir Path dir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v2/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            runBootCheck(dir, server.getAddress().getPort());
        } finally {
            server.stop(0);
        }

        assertThat(dir.resolve("docker.io/hosts.toml")).exists();
        assertThat(dir.resolve("other.example/hosts.toml")).exists();
    }

    @Test
    void bootCheckRemovesOnlyItsFilesWhenWoodshedIsDown(@TempDir Path dir) throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }

        runBootCheck(dir, port);

        assertThat(dir.resolve("docker.io/hosts.toml")).doesNotExist();
        assertThat(dir.resolve("other.example/hosts.toml")).exists();
    }

    @Test
    void bootCheckGivesUpOnAHungWoodshed(@TempDir Path dir) throws Exception {
        // Never accepted: the kernel completes the handshake and no response ever arrives.
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            runBootCheck(dir, socket.getLocalPort());
        }

        assertThat(dir.resolve("docker.io/hosts.toml")).doesNotExist();
    }

    private static void runBootCheck(Path certsDir, int port) throws IOException, InterruptedException {
        for (String registry : List.of("docker.io", "other.example")) {
            Files.createDirectories(certsDir.resolve(registry));
            Files.writeString(certsDir.resolve(registry).resolve("hosts.toml"), "");
        }
        String command = command("http://127.0.0.1:" + port, "docker.io,ghcr.io")
            .replace("/etc/docker/certs.d", certsDir.toString());
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", command).inheritIO();
        builder.environment().keySet().removeIf(name -> name.toLowerCase().endsWith("_proxy"));

        Process process = builder.start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("boot check finished").isTrue();
            assertThat(process.exitValue()).isZero();
        } finally {
            process.destroyForcibly();
        }
    }

    private static String command(String url, String registries) {
        List<String> items = new Yaml().load(WoodshedCloudInit.bootCheck(url, registries));
        assertThat(items).hasSize(1);
        return items.getFirst();
    }

    private static List<Map.Entry<String, String>> files(String url, String registries) {
        String yaml = WoodshedCloudInit.writeFiles(url, registries);
        Map<String, List<Map<String, String>>> document = new Yaml().load(yaml);
        assertThat(document).isNotNull();
        return document.get("write_files").stream()
            .map(file -> Map.entry(file.get("path"), file.get("content")))
            .toList();
    }

    private static String hostsToml(String server) {
        return "server = \"" + server + "\"\n\n"
            + "[host.\"" + URL + "\"]\n"
            + "  capabilities = [\"pull\", \"resolve\"]\n";
    }
}
