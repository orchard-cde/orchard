package dev.orchard.e2e;

import dev.orchard.api.dto.GroveResponse;
import dev.orchard.api.service.GroveService;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.fence.FenceApplication;
import dev.orchard.nursery.DevcontainerCli;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.trellis.OrchardApplication;
import dev.orchard.trellis.config.GatewayAddress;
import dev.orchard.vine.KubernetesClients;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.orchard.e2e.E2ETestConstants.E2E_SECRET_NAME;
import static dev.orchard.e2e.E2ETestConstants.GROVE_CLEARED_TIMEOUT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A pod grove's whole life on a real cluster ({@code scripts/setup-kind-e2e.sh}), with SSH through a
 * real gateway process that authenticates to a real fence. Trellis runs with OAuth2 off, so the
 * gateway's service token is fetched and sent but not validated.
 */
@SpringBootTest(
    classes = OrchardApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@AutoConfigureTestRestTemplate
@ActiveProfiles({"devserver", "e2etest"})
@ExtendWith({KubernetesPrerequisiteExtension.class, OutputCaptureExtension.class})
class KubernetesGroveE2ETest {

    private static final int GATEWAY_SSH_PORT = freePort();
    private static final String GATEWAY_CLIENT_SECRET = "e2e-gateway-secret";
    private static final Duration SSH_TIMEOUT = Duration.ofSeconds(60);
    private static final String GROVE_LABEL = "orchard.dev/grove-id";

    @TempDir
    static Path scratch;

    private static ConfigurableApplicationContext fence;
    private static String fenceUrl;
    private static Process gateway;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ProviderInstanceRegistry providers;

    @Autowired
    private DevcontainerCli devcontainerCli;

    @Autowired
    private GroveService groveService;

    @Autowired
    private GatewayAddress gatewayAddress;

    @Autowired
    private JdbcTemplate jdbc;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void gatewayAddress(DynamicPropertyRegistry registry) {
        registry.add("orchard.gateway.ssh-port", () -> GATEWAY_SSH_PORT);
    }

    /** The same arguments as {@link FenceLoginE2ETest}, which says why fence needs all of them here. */
    @BeforeAll
    static void startFence() {
        int fencePort = freePort();
        fenceUrl = "http://localhost:" + fencePort;
        fence = new SpringApplicationBuilder(FenceApplication.class)
            .run(
                "--server.port=" + fencePort,
                "--spring.security.oauth2.client.registration.google.client-id=test-google-client-id",
                "--spring.security.oauth2.client.registration.google.client-secret=test-google-client-secret",
                "--spring.security.oauth2.client.registration.google.scope=openid,profile,email",
                "--spring.security.oauth2.client.provider.google.issuer-uri=https://accounts.google.com",
                "--fence.issuer=" + fenceUrl,
                "--fence.signing-key.path=" + scratch.resolve("signing-key.jwk"),
                "--fence.client.client-id=orchard-ui",
                "--fence.client.redirect-uri=http://localhost:3000/callback",
                "--fence.client.post-logout-redirect-uri=http://localhost:3000/",
                "--fence.gateway-client.client-id=orchard-gateway",
                "--fence.gateway-client.client-secret=" + GATEWAY_CLIENT_SECRET,
                "--fence.upstream.registration-id=google",
                "--spring.autoconfigure.exclude="
                    + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                    + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration");
    }

    @AfterAll
    static void stopGatewayAndFence() throws InterruptedException {
        if (gateway != null) {
            gateway.destroy();
            if (!gateway.waitFor(10, TimeUnit.SECONDS)) {
                gateway.destroyForcibly();
            }
        }
        if (fence != null) {
            fence.close();
        }
    }

    @Test
    @Timeout(value = 45, unit = TimeUnit.MINUTES)
    void podGroveFlourishesServesSshKeepsItsVolumeAndClears(CapturedOutput output) throws Exception {
        GroveClient groves = new GroveClient("http://localhost:" + port);
        startGateway("http://localhost:" + port);
        // The API wants every key present; a null storageClass is the cluster's default.
        Map<String, Object> config = new HashMap<>();
        config.put("namespace", KubernetesPrerequisiteExtension.NAMESPACE);
        config.put("hostImage", KubernetesPrerequisiteExtension.HOST_IMAGE);
        config.put("storageClass", null);
        config.put("kubeconfig", KubernetesPrerequisiteExtension.kubeconfig().toString());
        var provider = groves.createProvider("kind", "kubernetes", config);
        String secret = "e2e-" + UUID.randomUUID();
        try (KubernetesClient cluster =
                 KubernetesClients.create(KubernetesPrerequisiteExtension.kubeconfig())) {
            try {
                groves.putSecret(E2E_SECRET_NAME, secret);
                UUID groveId = groves.plant("kind");
                try {
                    exercise(groves, cluster, groveId, provider.id(), secret);
                } finally {
                    groves.clearQuietly(groveId);
                }
            } finally {
                groves.deleteSecretQuietly(E2E_SECRET_NAME);
            }
        }
        assertThat(output.getAll()).as("trellis log: injection logged, value absent")
            .contains("Injected secrets [" + E2E_SECRET_NAME + "]")
            .doesNotContain(secret);
        assertThat(Files.readString(gatewayLog())).as("gateway log: written, secret absent")
            .contains("SeedlingRelay up")
            .doesNotContain(secret);
    }

    private void exercise(GroveClient groves, KubernetesClient cluster, UUID groveId, UUID providerId,
                          String secret) throws Exception {
        GroveResponse flourishing = groves.awaitRooted(groveId, "flourishing");
        assertThat(flourishing.plot().providerId()).as("flourishing: provider").isEqualTo(providerId);
        assertThat(flourishing.fruits()).as("flourishing: fruits").isNotEmpty();
        assertSecretDelivered(groveId, secret, "flourishing");
        SecretLeakProbe.assertRowsFree(jdbc, secret, "flourishing");
        SecretLeakProbe.assertApiFree(restTemplate, groveId, secret, "flourishing");
        assertThat(pods(cluster, groveId)).as("flourishing: pods").hasSize(1);
        assertThat(claims(cluster, groveId)).as("flourishing: claims").hasSize(1);

        PodPlot plot = podPlot(groveId, PlotState.ROOTED);
        GroveProvider provider = providers.provider(providerId);
        String hostIdentity = provider.host(plot).execute("id -un; id -nG");
        assertThat(hostIdentity.lines().findFirst()).as("grove host: user").contains("orchard");
        assertThat(hostIdentity.lines().skip(1).findFirst().orElse("").split("\\s+"))
            .as("grove host: groups of orchard").contains("docker");

        // smokeBee skips the test without curl, and takes a broken vine for that; here both must fail.
        assertThat(provider.vine(plot).commands().execute("command -v curl")).as("fruit curl").isNotBlank();
        GroveClient.smokeBee(restTemplate, provider, plot, groveId, secret);

        GroveClient.assertGatewaySshConfig(restTemplate, gatewayAddress, groveId);
        Ssh ssh = registerSshKey(groves, groveId);
        Fruit fruit = fruit(groveId);
        assertSshWorks(ssh, fruit);

        String marker = "marker-" + UUID.randomUUID();
        String markerFile = fruit.workspaceFolder() + "/orchard-e2e-marker";
        Result written = ssh.run("id -un && echo " + marker + " > " + markerFile + " && cat " + markerFile, null);
        assertThat(written.exit()).as("workspace write: %s", written).isZero();
        assertThat(written.out().lines()).as("workspace write by the devcontainer user")
            .containsExactly(fruit.remoteUser(), marker);

        groves.stopAndAwaitDormant(groveId);
        assertThat(pods(cluster, groveId)).as("stop: no pod").isEmpty();
        assertThat(claims(cluster, groveId)).as("stop: one claim").hasSize(1);

        groves.start(groveId);
        groves.awaitRooted(groveId, "start");
        assertSecretDelivered(groveId, secret, "start");
        assertResumed(ssh, groveId, markerFile, marker, fruit.containerId(), "start");

        cluster.pods().inNamespace(KubernetesPrerequisiteExtension.NAMESPACE)
            .withLabel(GROVE_LABEL, groveId.toString()).delete();
        await().atMost(GROVE_CLEARED_TIMEOUT)
            .untilAsserted(() -> assertThat(pods(cluster, groveId)).as("pod deleted by hand").isEmpty());
        groves.stopAndAwaitDormant(groveId);
        groves.start(groveId);
        groves.awaitRooted(groveId, "recover");
        assertResumed(ssh, groveId, markerFile, marker, fruit.containerId(), "recover");

        SecretLeakProbe.assertRowsFree(jdbc, secret, "recover");
        SecretLeakProbe.assertApiFree(restTemplate, groveId, secret, "recover");

        groves.clearAndAwaitCleared(groveId);
        await().atMost(GROVE_CLEARED_TIMEOUT).untilAsserted(() -> {
            assertThat(pods(cluster, groveId)).as("clear: no pod").isEmpty();
            assertThat(claims(cluster, groveId)).as("clear: no claim").isEmpty();
        });
    }

    private void assertSshWorks(Ssh ssh, Fruit fruit) throws Exception {
        Result command = ssh.run("echo out; echo err >&2; exit 7", null);
        assertThat(command.out()).as("ssh command: stdout (%s)", command).isEqualTo("out\n");
        assertThat(command.err()).as("ssh command: stderr (%s)", command).isEqualTo("err\n");
        assertThat(command.exit()).as("ssh command: exit code (%s)", command).isEqualTo(7);

        Result piped = ssh.run("cat", "x");
        assertThat(piped.out()).as("printf x | ssh cat (%s)", piped).isEqualTo("x");
        assertThat(piped.exit()).as("printf x | ssh cat: exit code (%s)", piped).isZero();

        // The arithmetic keeps the expected text out of what the terminal echoes back.
        Result shell = ssh.shell("tty; echo answer-$((6*7)); echo user-$(id -un); exit 5\n");
        assertThat(shell.out()).as("interactive shell (%s)", shell)
            .contains("/dev/pts/", "answer-42", "user-" + fruit.remoteUser());
        assertThat(shell.exit()).as("interactive shell: exit code (%s)", shell).isEqualTo(5);
    }

    private void assertResumed(Ssh ssh, UUID groveId, String markerFile, String marker, String containerId,
                               String step) throws Exception {
        Result read = ssh.run("cat " + markerFile, null);
        assertThat(read.out()).as("%s: the workspace file survived (%s)", step, read).isEqualTo(marker + "\n");
        assertThat(fruit(groveId).containerId()).as("%s: same container", step).isEqualTo(containerId);
    }

    private void assertSecretDelivered(UUID groveId, String secret, String step) throws Exception {
        var fruit = GroveClient.PrimaryFruit.of(groveService, providers, groveId);
        GroveClient.assertSecretDelivered(devcontainerCli, fruit, E2E_SECRET_NAME, secret, step);
    }

    private Fruit fruit(UUID groveId) {
        return groveService.getGrove(groveId).orElseThrow().fruits().getFirst();
    }

    private PodPlot podPlot(UUID groveId, PlotState state) {
        PodPlot plot = (PodPlot) groveService.getGrove(groveId).orElseThrow().plot();
        assertThat(plot.state()).as("plot state").isEqualTo(state);
        return plot;
    }

    private static List<Pod> pods(KubernetesClient cluster, UUID groveId) {
        return cluster.pods().inNamespace(KubernetesPrerequisiteExtension.NAMESPACE)
            .withLabel(GROVE_LABEL, groveId.toString()).list().getItems();
    }

    private static List<PersistentVolumeClaim> claims(KubernetesClient cluster, UUID groveId) {
        return cluster.persistentVolumeClaims().inNamespace(KubernetesPrerequisiteExtension.NAMESPACE)
            .withLabel(GROVE_LABEL, groveId.toString()).list().getItems();
    }

    private static Path gatewayLog() {
        return scratch.resolve("gateway.log");
    }

    private static void startGateway(String trellisUrl) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-jar", KubernetesPrerequisiteExtension.gatewayJar().toString());
        Map<String, String> env = builder.environment();
        env.put("GATEWAY_SSH_PORT", String.valueOf(GATEWAY_SSH_PORT));
        env.put("GATEWAY_ADMIN_PORT", String.valueOf(freePort()));
        env.put("GATEWAY_HOST_KEY_PATH", scratch.resolve("gateway-host-key").toString());
        env.put("GATEWAY_FENCE_ISSUER_URI", fenceUrl);
        env.put("GATEWAY_OAUTH2_CLIENT_SECRET", GATEWAY_CLIENT_SECRET);
        env.put("KUBECONFIG", KubernetesPrerequisiteExtension.kubeconfig().toString());
        env.put("GATEWAY_TRELLIS_BASE_URL", trellisUrl);
        env.remove("KUBERNETES_SERVICE_HOST");
        builder.redirectErrorStream(true).redirectOutput(gatewayLog().toFile());
        gateway = builder.start();
        await().atMost(Duration.ofMinutes(2)).failFast("gateway exited; see " + gatewayLog(), () -> !gateway.isAlive())
            .ignoreExceptions()
            .until(() -> {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", GATEWAY_SSH_PORT), 1000);
                    return true;
                }
            });
    }

    private Ssh registerSshKey(GroveClient groves, UUID groveId) throws Exception {
        Path key = scratch.resolve("cultivator-key");
        Process keygen = new ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", key.toString())
            .inheritIO().start();
        assertThat(keygen.waitFor()).as("ssh-keygen exit code").isZero();
        groves.registerSshKey("e2e", Files.readString(Path.of(key + ".pub")).trim());

        String block = restTemplate.getForObject("/api/groves/" + groveId + "/ssh-config", String.class);
        String alias = block.lines().filter(line -> line.startsWith("Host ")).findFirst().orElseThrow()
            .substring("Host ".length()).trim();
        Path config = Files.writeString(scratch.resolve("ssh_config"), block);
        return new Ssh(List.of("ssh", "-F", config.toString(), "-i", key.toString(),
            "-o", "IdentitiesOnly=yes", "-o", "IdentityAgent=none", "-o", "BatchMode=yes",
            "-o", "StrictHostKeyChecking=no", "-o", "UserKnownHostsFile=/dev/null", "-o", "LogLevel=ERROR"),
            alias);
    }

    private record Result(int exit, String out, String err) {}

    private record Ssh(List<String> prefix, String alias) {

        /** Runs {@code command}; {@code stdin} is sent and closed. */
        Result run(String command, String stdin) throws Exception {
            List<String> argv = new ArrayList<>(prefix);
            argv.add(alias);
            argv.add(command);
            return execute(argv, stdin == null ? "" : stdin, true);
        }

        /** A login shell on a PTY, typed into; stdin stays open, so the shell has to exit itself. */
        Result shell(String typed) throws Exception {
            List<String> argv = new ArrayList<>(prefix);
            argv.add("-tt");
            argv.add(alias);
            return execute(argv, typed, false);
        }

        private static Result execute(List<String> argv, String stdin, boolean closeStdin) throws Exception {
            Path out = Files.createTempFile(scratch, "ssh", ".out");
            Path err = Files.createTempFile(scratch, "ssh", ".err");
            Process process = new ProcessBuilder(argv)
                .redirectOutput(out.toFile()).redirectError(err.toFile()).start();
            try (OutputStream in = process.getOutputStream()) {
                in.write(stdin.getBytes(StandardCharsets.UTF_8));
                in.flush();
                if (closeStdin) {
                    in.close();
                }
                boolean finished = process.waitFor(SSH_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                }
                assertThat(finished).as("%s should end within %s; stdout: %s; stderr: %s", argv, SSH_TIMEOUT,
                    Files.readString(out), Files.readString(err)).isTrue();
            }
            return new Result(process.exitValue(), Files.readString(out), Files.readString(err));
        }
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
