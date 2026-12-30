package dev.orchard.e2e;

import dev.orchard.api.dto.GroveResponse;
import dev.orchard.api.service.GroveFileInstaller;
import dev.orchard.core.model.GroveState;
import dev.orchard.vine.CommandRunner;
import io.kubernetes.client.custom.IntOrString;
import io.kubernetes.client.openapi.models.V1ConfigMap;
import io.kubernetes.client.openapi.models.V1ConfigMapVolumeSource;
import io.kubernetes.client.openapi.models.V1Container;
import io.kubernetes.client.openapi.models.V1HTTPGetAction;
import io.kubernetes.client.openapi.models.V1KeyToPath;
import io.kubernetes.client.openapi.models.V1Namespace;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import io.kubernetes.client.openapi.models.V1PodSpec;
import io.kubernetes.client.openapi.models.V1Probe;
import io.kubernetes.client.openapi.models.V1SeccompProfile;
import io.kubernetes.client.openapi.models.V1SecurityContext;
import io.kubernetes.client.openapi.models.V1Service;
import io.kubernetes.client.openapi.models.V1ServicePort;
import io.kubernetes.client.openapi.models.V1ServiceSpec;
import io.kubernetes.client.openapi.models.V1Volume;
import io.kubernetes.client.openapi.models.V1VolumeMount;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Stream;
import static dev.orchard.e2e.E2ETestConstants.GROVE_FLOURISHING_TIMEOUT;
import static dev.orchard.e2e.E2ETestConstants.POLL_INTERVAL;
import dev.orchard.api.service.GroveService;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.trellis.OrchardApplication;
import dev.orchard.trellis.config.GatewayAddress;
import dev.orchard.vine.KubernetesClients;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.apis.CoreV1Api;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaim;
import io.kubernetes.client.openapi.models.V1Pod;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.orchard.e2e.E2ETestConstants.E2E_SECRET_NAME;
import static dev.orchard.e2e.E2ETestConstants.GROVE_CLEARED_TIMEOUT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * A pod grove's whole life on a real cluster ({@code scripts/setup-kind-e2e.sh}), with SSH through a
 * real gateway process that authenticates to a real fence. Trellis runs with OAuth2 off, so the
 * gateway's service token is fetched and sent but not validated.
 *
 * <p>The test makes the grove namespace with the labels the provider needs, for the admission policy the
 * setup script applies, and serves the fixture repository ({@code resources/kubernetes-fixture}) from a
 * pod in the cluster. No pod the provider creates may be privileged.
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
    private static final String GROVE_LABEL = "orchard.org/grove-id";

    @TempDir
    static Path scratch;

    private static final String FIXTURE_NAMESPACE = "orchard-e2e-git";
    private static final String FIXTURE_URL = "http://git." + FIXTURE_NAMESPACE + ".svc.cluster.local:8080/fixture.git";
    private static final String MIRROR_CONFIG_MAP = "woodshed-mirror";

    /** Each test makes its own instance. */
    private final String providerName = "kind-" + UUID.randomUUID();

    private static ConfigurableApplicationContext fence;
    private static String fenceUrl;
    private static Process gateway;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ProviderInstanceRegistry providers;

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
        // Only one test starts it. For the others it does not resolve, and plants go on without it.
        registry.add("orchard.woodshed.url", () -> WoodshedPod.URL);
        registry.add("orchard.woodshed.buildkit-config-map", () -> MIRROR_CONFIG_MAP);
    }

    @BeforeAll
    static void prepareCluster() throws Exception {
        try (var cluster = new Cluster()) {
            // Rootless BuildKit needs seccomp and AppArmor unconfined, which only this level admits; the
            // admission policy holds the namespace to baseline but for that.
            cluster.namespace(KubernetesPrerequisiteExtension.NAMESPACE, Map.of(
                "pod-security.kubernetes.io/enforce", "privileged", "orchard.org/groves", "true"));
            cluster.serveFixture();
            cluster.mirrorConfig(MIRROR_CONFIG_MAP, WoodshedPod.URL);
        }
    }

    @BeforeAll
    static void startFence() {
        int fencePort = freePort();
        fenceUrl = "http://localhost:" + fencePort;
        fence = FenceLoginE2ETest.startFence(fencePort, scratch.resolve("signing-key.jwk").toString(),
            GATEWAY_CLIENT_SECRET);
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
    void podGroveFlourishesServesSshKeepsItsFilesystemAndClears(CapturedOutput output) throws Exception {
        GroveClient groves = new GroveClient("http://localhost:" + port);
        startGateway("http://localhost:" + port);
        String secret = "e2e-" + UUID.randomUUID();
        try (var cluster = new Cluster(); var watch = cluster.watchPods()) {
            UUID providerId = createProvider(groves);
            try {
                groves.putSecret(E2E_SECRET_NAME, secret);
                UUID groveId = groves.plant(FIXTURE_URL, "main", providerName);
                try {
                    exercise(groves, cluster.api, groveId, providerId, secret);
                } finally {
                    groves.clearQuietly(groveId);
                }
            } finally {
                groves.deleteSecretQuietly(E2E_SECRET_NAME);
            }
            watch.assertNonePrivileged("plant", "grove");
        }
        assertThat(output.getAll()).as("trellis log: injection logged, value absent")
            .contains("Injected secrets [" + E2E_SECRET_NAME + "]", "Ignoring build.options --network")
            .doesNotContain(secret);
        assertThat(Files.readString(gatewayLog())).as("gateway log: written, secret absent")
            .contains("SeedlingRelay up")
            .doesNotContain(secret);
    }

    /** The shipped policy, asked as the cluster's administrator: nothing is stored. */
    @Test
    void theGroveNamespaceAdmitsOnlyBaselinePodsButForAPlantsBuildKit() throws ApiException {
        try (var cluster = new Cluster()) {
            var privileged = new V1SecurityContext().privileged(true);
            var unconfined = new V1SecurityContext().runAsUser(1000L)
                .seccompProfile(new V1SeccompProfile().type("Unconfined"));
            for (String role : List.of("grove", "plant")) {
                assertThatThrownBy(() -> cluster.dryRun(KubernetesPrerequisiteExtension.NAMESPACE, role, "buildkitd",
                    privileged)).as("privileged, role %s", role).hasMessageContaining("privileged is forbidden");
            }
            assertThatThrownBy(() -> cluster.dryRun(KubernetesPrerequisiteExtension.NAMESPACE, "grove", "buildkitd",
                unconfined)).as("unconfined outside a plant pod").hasMessageContaining("seccomp is forbidden");
            assertThatThrownBy(() -> cluster.dryRun(KubernetesPrerequisiteExtension.NAMESPACE, "plant", "builder",
                unconfined)).as("an unconfined builder").hasMessageContaining("seccomp is forbidden");
            cluster.dryRun(KubernetesPrerequisiteExtension.NAMESPACE, "plant", "buildkitd", unconfined);
            // Without the label the policy does not apply, which is what the provider looks for.
            cluster.dryRun("default", "grove", "buildkitd", privileged);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void dockerInDockerFlourishesUnprivilegedAndSurvivesARestart(CapturedOutput output) throws Exception {
        inGrove("dind", (groves, cluster, groveId, provider) -> {
            assertThat(output.getAll()).as("trellis log: each thing ignored, and who asked for it").contains(
                "Ignoring privileged (asked for by feature ghcr.io/devcontainers/features/docker-in-docker",
                "Ignoring capAdd for plot", "Ignoring securityOpt for plot",
                "Ignoring mounts (type bind) for plot", "Ignoring runArgs --network for plot");
            assertUnprivileged(cluster, groveId);
            PodPlot plot = podPlot(groveId, PlotState.ROOTED);
            assertThat(provider.vine(plot).commands().execute("cat \"$HOME/lifecycle\"")).isEqualTo("post-start\n");

            groves.stopAndAwaitDormant(groveId);
            groves.start(groveId);
            groves.awaitRooted(groveId, "start");

            assertUnprivileged(cluster, groveId);
            assertThat(provider.vine(plot).commands().execute("cat \"$HOME/lifecycle\""))
                .as("start: post-start again").isEqualTo("post-start\npost-start\n");
        });
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void aComposeServiceIsBuiltAsASingleContainer(CapturedOutput output) throws Exception {
        inGrove("compose", (groves, cluster, groveId, provider) -> {
            assertThat(output.getAll()).as("trellis log: the rest of the project is left out").contains(
                "Ignoring everything of the compose project but the image or build of service app");
            assertThat(pods(cluster, groveId)).as("one pod: no sidecar").hasSize(1);
            PodPlot plot = podPlot(groveId, PlotState.ROOTED);
            CommandRunner enter = provider.vine(plot).commands();
            assertThat(enter.execute("id -un; pwd; echo \"$E2E_CONTAINER_ENV\"").lines())
                .as("remoteUser, workspaceFolder and containerEnv")
                .containsExactly("vscode", "/workspaces/project", "from-container-env");
            assertThat(enter.execute("cat /etc/orchard-e2e-compose /etc/orchard-e2e-feature").lines())
                .as("the service's build with its args and target, and the feature")
                .containsExactly("from-dot-env", "installed");
            assertThat(enter.execute("git status --porcelain").trim()).as("the workspace is as cloned").isEmpty();
            // The pod is root's; its own command, whose loop sleeps, runs under enter as containerUser.
            assertThat(provider.host(plot).execute(
                    "ps -C sleep -o uid=,gid= | awk '{print $1\":\"$2}' | sort -u; getent passwd 1001").lines())
                .as("the image's numeric USER runs the pod's command, and is listed for it")
                .containsExactly("1001:0", "orchard-1001:*:1001:0::/:/bin/sh");
        });
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void aDevfileGroveRunsItsImageInProjects() throws Exception {
        inGrove("devfile", (groves, cluster, groveId, provider) -> {
            PodPlot plot = podPlot(groveId, PlotState.ROOTED);
            CommandRunner enter = provider.vine(plot).commands();
            assertThat(fruit(groveId).workspaceFolder()).isEqualTo("/projects");
            assertThat(enter.execute("pwd; echo \"$E2E_DEVFILE_ENV\"; cat prepared \"$HOME/lifecycle\"").lines())
                .as("folder, env, preStart and postStart")
                .containsExactly("/projects", "from-devfile", "prepared", "post-start");
            assertThat(enter.execute("git status --porcelain").lines())
                .as("only preStart's file is new in the workspace").containsExactly("?? prepared");

            groves.stopAndAwaitDormant(groveId);
            groves.start(groveId);
            groves.awaitRooted(groveId, "start");

            assertThat(enter.execute("cat \"$HOME/lifecycle\"")).as("start: postStart again")
                .isEqualTo("post-start\npost-start\n");
        });
    }

    /**
     * A real Woodshed in the cluster, which the server points at. The last plant is with the process
     * frozen, accepting and never answering.
     */
    @Test
    @Timeout(value = 45, unit = TimeUnit.MINUTES)
    void aPlantPullsItsImageThroughWoodshedAndDoesNotFailWithIt() throws Exception {
        try (var cluster = new Cluster(); var woodshed = WoodshedPod.start(cluster.api)) {
            plantOnce();

            List<String[]> blobs = woodshed.accessLog().stream()
                .filter(line -> line.startsWith("GET /v2/devcontainers/base/blobs/"))
                .map(line -> line.split(" ", 6))
                .toList();
            assertThat(blobs).as("BuildKit's blob requests").isNotEmpty().allSatisfy(request -> {
                assertThat(request[1]).endsWith("?ns=mcr.microsoft.com");
                assertThat(request[3]).as("status").isEqualTo("200");
                assertThat(request[5]).as("user agent").startsWith("buildkit");
            });
            long served = blobs.stream().mapToLong(request -> Long.parseLong(request[4])).sum();
            System.err.println("[woodshed-e2e] BuildKit pulled " + blobs.size() + " blobs, " + served + " bytes: "
                + String.join(" ", blobs.getLast()));
            assertThat(served).as("bytes served to BuildKit").isGreaterThan(50_000_000);

            List<String> before = woodshed.accessLog();
            woodshed.freeze();
            try {
                plantOnce();
            } finally {
                woodshed.resume();
            }
            await().atMost(Duration.ofMinutes(1)).untilAsserted(() ->
                assertThat(woodshed.accessLog().subList(before.size(), woodshed.accessLog().size()))
                    .as("only the check, answered once resumed")
                    .isNotEmpty().allMatch(line -> line.startsWith("GET /v2/ ")));
        }
    }

    /** Plants the devfile fixture through a new instance, and clears it. */
    private void plantOnce() {
        GroveClient groves = new GroveClient("http://localhost:" + port);
        String name = "kind-" + UUID.randomUUID();
        createProvider(groves, name);
        UUID groveId = groves.plant(FIXTURE_URL, "devfile", name);
        try {
            groves.awaitRooted(groveId, "devfile");
            groves.clearAndAwaitCleared(groveId);
        } finally {
            groves.clearQuietly(groveId);
        }
    }

    private interface GroveCheck {
        void check(GroveClient groves, CoreV1Api cluster, UUID groveId, GroveProvider provider) throws Exception;
    }

    /** Plants the fixture's {@code branch}, checks the flourishing grove and clears it. */
    private void inGrove(String branch, GroveCheck check) throws Exception {
        GroveClient groves = new GroveClient("http://localhost:" + port);
        try (var cluster = new Cluster(); var watch = cluster.watchPods()) {
            UUID providerId = createProvider(groves);
            UUID groveId = groves.plant(FIXTURE_URL, branch, providerName);
            try {
                groves.awaitRooted(groveId, branch);
                check.check(groves, cluster.api, groveId, providers.provider(providerId));
                groves.clearAndAwaitCleared(groveId);
                assertThat(pods(cluster.api, groveId)).as("clear: no pod").isEmpty();
                assertThat(claims(cluster.api, groveId)).as("clear: no claim").isEmpty();
            } finally {
                groves.clearQuietly(groveId);
            }
            watch.assertNonePrivileged("plant", "grove");
        }
    }

    /** The grove pod has nothing the devcontainer asked for. */
    private static void assertUnprivileged(CoreV1Api cluster, UUID groveId) throws ApiException {
        List<V1Pod> found = pods(cluster, groveId);
        assertThat(found).as("grove pod").hasSize(1);
        var spec = found.getFirst().getSpec();
        var security = spec.getContainers().getFirst().getSecurityContext();
        assertThat(security.getPrivileged()).as("privileged").isNull();
        assertThat(security.getCapabilities()).as("capabilities").isNull();
        assertThat(security.getSeccompProfile().getType()).as("seccomp").isEqualTo("RuntimeDefault");
        assertThat(spec.getVolumes()).as("volumes").allMatch(volume -> volume.getHostPath() == null);
    }

    private UUID createProvider(GroveClient groves) {
        return createProvider(groves, providerName);
    }

    private UUID createProvider(GroveClient groves, String name) {
        // The API wants every key present: a null storageClass is the cluster's default, and a null
        // builderImage the provider's own default.
        Map<String, Object> config = new HashMap<>();
        config.put("namespace", KubernetesPrerequisiteExtension.NAMESPACE);
        config.put("builderImage", null);
        config.put("storageClass", null);
        config.put("kubeconfig", KubernetesPrerequisiteExtension.kubeconfig().toString());
        return groves.createProvider(name, "kubernetes", config).id();
    }

    private void exercise(GroveClient groves, CoreV1Api cluster, UUID groveId, UUID providerId,
                          String secret) throws Exception {
        GroveResponse flourishing = groves.awaitRooted(groveId, "flourishing");
        assertThat(flourishing.plot().providerId()).as("flourishing: provider").isEqualTo(providerId);
        assertThat(flourishing.fruits()).as("flourishing: fruits").isNotEmpty();
        SecretLeakProbe.assertRowsFree(jdbc, secret, "flourishing");
        SecretLeakProbe.assertApiFree(restTemplate, groveId, secret, "flourishing");
        assertThat(pods(cluster, groveId)).as("flourishing: pods").hasSize(1);
        assertThat(claims(cluster, groveId)).as("flourishing: claims").hasSize(1);

        PodPlot plot = podPlot(groveId, PlotState.ROOTED);
        GroveProvider provider = providers.provider(providerId);
        Fruit fruit = fruit(groveId);
        assertThat(fruit.remoteUser()).as("remote user").isEqualTo("vscode");
        assertSecretDelivered(provider, plot, fruit, secret, "flourishing");
        assertBuiltAsConfigured(provider, plot, fruit);

        // smokeBee skips the test without curl, and takes a broken vine for that; here both must fail.
        assertThat(provider.vine(plot).commands().execute("command -v curl")).as("fruit curl").isNotBlank();
        ContainerGroveE2ETest.smokeBee(restTemplate, groveId, provider, plot, secret);

        GroveClient.assertGatewaySshConfig(restTemplate, gatewayAddress, groveId);
        Ssh ssh = registerSshKey(groves, groveId);
        assertSshWorks(ssh, fruit);
        assertSshWithoutAPty(ssh);
        assertUserAndFolderComeFromTheRoute(ssh, provider, plot, fruit, groveId);

        String marker = "marker-" + UUID.randomUUID();
        String markerFile = fruit.workspaceFolder() + "/orchard-e2e-marker";
        Result written = ssh.run("id -un && echo " + marker + " > " + markerFile
            + " && echo " + marker + " | sudo tee /etc/orchard-e2e-marker", null);
        assertThat(written.exit()).as("writes: %s", written).isZero();
        assertThat(written.out().lines()).as("writes by the devcontainer user, and as root through sudo")
            .containsExactly(fruit.remoteUser(), marker);

        groves.stopAndAwaitDormant(groveId);
        assertThat(pods(cluster, groveId)).as("stop: no pod").isEmpty();
        assertThat(claims(cluster, groveId)).as("stop: one claim").hasSize(1);

        groves.start(groveId);
        groves.awaitRooted(groveId, "start");
        assertSecretDelivered(provider, plot, fruit, secret, "start");
        assertResumed(ssh, groveId, markerFile, marker, fruit.containerId(), "start");
        assertThat(provider.vine(plot).commands().execute("cat \"$HOME/lifecycle\""))
            .as("start: the plant's hooks ran once, post-start again")
            .isEqualTo("on-create\npost-create\npost-start\npost-start\n");
        assertBackgroundProcessRuns(provider.vine(plot).commands(), "start");
        assertThat(provider.vine(plot).commands().execute("cat /var/lib/hello/starts"))
            .as("start: the feature's entrypoint ran again, on the volume it had").isEqualTo("started\nstarted\n");

        cluster.deleteCollectionNamespacedPod(KubernetesPrerequisiteExtension.NAMESPACE)
            .labelSelector(GROVE_LABEL + "=" + groveId).execute();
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

    /** What the fixture's Dockerfile, feature, environment and lifecycle commands leave behind. */
    private void assertBuiltAsConfigured(GroveProvider provider, PodPlot plot, Fruit fruit) throws Exception {
        CommandRunner enter = provider.vine(plot).commands();
        assertThat(enter.execute("id -un; pwd; echo \"$HOME\"").lines()).as("enter: user, folder and home")
            .containsExactly("vscode", fruit.workspaceFolder(), "/home/vscode");
        assertThat(provider.host(plot).execute("id -un").trim()).as("the pod's own user").isEqualTo("root");
        assertThat(enter.execute("echo \"$E2E_CONTAINER_ENV $E2E_REMOTE_ENV\"").trim()).as("environment")
            .isEqualTo("from-container-env from-container-env-remote");
        assertThat(enter.execute("cat /etc/orchard-e2e-image initialized").lines())
            .as("the Dockerfile's step and initializeCommand").containsExactly("built", "initialized");
        assertThat(enter.execute("cat \"$HOME/lifecycle\"")).as("hooks, in order")
            .isEqualTo("on-create\npost-create\npost-start\n");
        assertThat(enter.execute("cat \"$HOME/head\"").trim()).as("git in the workspace").matches("[0-9a-f]{40}");
        assertThat(enter.execute("cat /var/lib/hello/starts; grep -c ' /var/lib/hello ' /proc/mounts").lines())
            .as("the feature's entrypoint and volume").containsExactly("started", "1");
        assertThat(enter.execute("grep '^Seccomp:' /proc/self/status").split("\\s+")[1])
            .as("seccomp: filtered").isEqualTo("2");
        assertBackgroundProcessRuns(enter, "flourishing");
        // The image's /bin is a link; in the pod it is a mounted directory, and packages must still install.
        assertThat(enter.execute("sudo sh -c 'apt-get update -qq && apt-get install -qq -y sl >/dev/null'"
            + " && test -x /usr/games/sl && echo installed", 600).trim()).as("apt").endsWith("installed");
    }

    /** What postStartCommand left in the background, with no redirection, outlives the hook's exec. */
    private static void assertBackgroundProcessRuns(CommandRunner enter, String step) throws Exception {
        assertThat(enter.execute("pgrep -f '^sleep 86400$'").lines())
            .as("%s: postStartCommand's background process", step).hasSize(1);
    }

    private void assertSecretDelivered(GroveProvider provider, PodPlot plot, Fruit fruit, String secret,
                                       String step) throws Exception {
        CommandRunner enter = provider.vine(plot).commands();
        assertThat(enter.execute("sh -lc 'printf %s \"$" + E2E_SECRET_NAME + "\"'").trim())
            .as("%s: a login shell sees the secret", step).isEqualTo(secret);
        assertThat(enter.execute("printf %s \"${" + E2E_SECRET_NAME + "-}\"").trim())
            .as("%s: a plain exec gets no value", step).isEmpty();
        assertThat(enter.execute("stat -c '%U %G %a' " + GroveFileInstaller.FRUIT_SECRETS_PATH).trim())
            .as("%s: secrets file ownership", step).isEqualTo("root " + fruit.remoteUser() + " 440");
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

    /**
     * Without a PTY the session ends when the command does, whatever input it left unread, with all
     * the command's output intact.
     */
    private void assertSshWithoutAPty(Ssh ssh) throws Exception {
        // Ends in the start of the gateway's end-of-output marker, which must not be taken for one.
        byte[] binary = new byte[4 << 20];
        new Random().nextBytes(binary);
        byte[] tail = "\u001eorchard-exit:".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(tail, 0, binary, binary.length - tail.length, tail.length);
        Path input = Files.write(scratch.resolve("binary-input"), binary);

        SoftAssertions.assertSoftly(softly -> {
            try {
                Bytes echoed = ssh.pipe("tee /tmp/orchard-binary; cat /tmp/orchard-binary >&2", input);
                softly.assertThat(echoed.exit()).as("binary: exit code").isZero();
                softly.assertThat(echoed.out()).as("binary: stdout").isEqualTo(binary);
                softly.assertThat(echoed.err()).as("binary: stderr").isEqualTo(binary);

                softly.assertThat(ssh.pipe("exit 4", input).exit())
                    .as("exit with input left unread (-1: the session did not end)").isEqualTo(4);

                Bytes background = ssh.pipe("(sleep 5; echo late) & echo now", null);
                softly.assertThat(new String(background.out(), StandardCharsets.UTF_8))
                    .as("output of a process left in the background").isEqualTo("now\n");

                softly.assertThat(ssh.endlessInput("exit 4"))
                    .as("yes | ssh exit 4 (-1: the session did not end)").isEqualTo(4);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    /** With other defaults in the pod's entry script, SSH still lands where the route says. */
    private void assertUserAndFolderComeFromTheRoute(Ssh ssh, GroveProvider provider, PodPlot plot, Fruit fruit,
                                                     UUID groveId) throws Exception {
        assertThat(fruit.containerId()).as("container id")
            .isEqualTo(KubernetesPrerequisiteExtension.NAMESPACE + "/" + plot.podName());
        assertThat(restTemplate.getForObject("/api/gateway/groves/" + groveId, String.class)).as("route").contains(
            "\"podName\":\"" + plot.podName() + "\"", "\"user\":\"" + fruit.remoteUser() + "\"",
            "\"workspaceFolder\":\"" + fruit.workspaceFolder() + "\"");

        CommandRunner root = provider.host(plot);
        root.execute("cp /.orchard/defaults /tmp/orchard-defaults"
            + " && sed -i 's/^orchard_user=.*/orchard_user=root/; s|^orchard_workdir=.*|orchard_workdir=/|'"
            + " /.orchard/defaults");
        try {
            assertThat(provider.vine(plot).commands().execute("pwd").trim()).as("the changed default").isEqualTo("/");
            Result landed = ssh.run("id -un; pwd", null);
            assertThat(landed.out().lines()).as("ssh: user and folder (%s)", landed)
                .containsExactly(fruit.remoteUser(), fruit.workspaceFolder());
        } finally {
            root.execute("cp /tmp/orchard-defaults /.orchard/defaults");
        }
    }

    private void assertResumed(Ssh ssh, UUID groveId, String markerFile, String marker, String containerId,
                               String step) throws Exception {
        Result read = ssh.run("cat " + markerFile + " /etc/orchard-e2e-marker && test -x /usr/games/sl", null);
        assertThat(read.out()).as("%s: the workspace and /etc files survived (%s)", step, read)
            .isEqualTo(marker + "\n" + marker + "\n");
        assertThat(read.exit()).as("%s: the installed package survived (%s)", step, read).isZero();
        assertThat(fruit(groveId).containerId()).as("%s: same container", step).isEqualTo(containerId);
    }

    private Fruit fruit(UUID groveId) {
        return groveService.getGrove(groveId).orElseThrow().fruits().getFirst();
    }

    private PodPlot podPlot(UUID groveId, PlotState state) {
        PodPlot plot = (PodPlot) groveService.getGrove(groveId).orElseThrow().plot();
        assertThat(plot.state()).as("plot state").isEqualTo(state);
        return plot;
    }

    private static List<V1Pod> pods(CoreV1Api cluster, UUID groveId) throws ApiException {
        return cluster.listNamespacedPod(KubernetesPrerequisiteExtension.NAMESPACE)
            .labelSelector(GROVE_LABEL + "=" + groveId).execute().getItems();
    }

    private static List<V1PersistentVolumeClaim> claims(CoreV1Api cluster, UUID groveId) throws ApiException {
        return cluster.listNamespacedPersistentVolumeClaim(KubernetesPrerequisiteExtension.NAMESPACE)
            .labelSelector(GROVE_LABEL + "=" + groveId).execute().getItems();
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

    /** The cluster as its administrator sees it. */
    private static final class Cluster implements AutoCloseable {

        private final ApiClient client = KubernetesClients.create(KubernetesPrerequisiteExtension.kubeconfig());
        private final CoreV1Api api = new CoreV1Api(client);

        void dryRun(String namespace, String role, String container, V1SecurityContext security)
                throws ApiException {
            api.createNamespacedPod(namespace, new V1Pod()
                .metadata(new V1ObjectMeta().name("admission-probe").labels(Map.of("orchard.org/role", role)))
                .spec(new V1PodSpec().addContainersItem(new V1Container()
                    .name(container)
                    .image("registry.k8s.io/pause:3.10.1")
                    .securityContext(security)))).dryRun("All").execute();
        }

        /**
         * The mirror config a deployment renders for Woodshed: every registry goes through it, and its own
         * plain-HTTP table is marked so.
         */
        void mirrorConfig(String name, String url) throws ApiException {
            try {
                api.deleteNamespacedConfigMap(name, KubernetesPrerequisiteExtension.NAMESPACE).execute();
            } catch (ApiException e) {
                if (e.getCode() != 404) {
                    throw e;
                }
            }
            String mirror = java.net.URI.create(url).getRawAuthority();
            StringBuilder toml = new StringBuilder();
            for (String registry : List.of("docker.io", "mcr.microsoft.com", "ghcr.io")) {
                toml.append("[registry.\"").append(registry).append("\"]\n  mirrors = [\"").append(mirror).append("\"]\n");
            }
            toml.append("[registry.\"").append(mirror).append("\"]\n  http = true\n");
            api.createNamespacedConfigMap(KubernetesPrerequisiteExtension.NAMESPACE, new V1ConfigMap()
                .metadata(new V1ObjectMeta().name(name))
                .data(Map.of("buildkitd.toml", toml.toString()))).execute();
        }

        void namespace(String name, Map<String, String> labels) throws ApiException {
            var metadata = new V1ObjectMeta().name(name).labels(labels);
            try {
                api.createNamespace(new V1Namespace().metadata(metadata)).execute();
            } catch (ApiException e) {
                if (e.getCode() != 409) {
                    throw e;
                }
                assertThat(api.readNamespace(name).execute().getMetadata().getLabels())
                    .as("namespace %s", name).containsAllEntriesOf(metadata.getLabels());
            }
        }

        /** A git server holding the fixture, made anew so that it has this build's files. */
        void serveFixture() throws Exception {
            try {
                api.deleteNamespace(FIXTURE_NAMESPACE).execute();
            } catch (ApiException e) {
                if (e.getCode() != 404) {
                    throw e;
                }
            }
            // A namespace still terminating refuses new objects.
            await().atMost(Duration.ofMinutes(3)).until(() -> {
                try {
                    api.readNamespace(FIXTURE_NAMESPACE).execute();
                    return false;
                } catch (ApiException e) {
                    return e.getCode() == 404;
                }
            });
            namespace(FIXTURE_NAMESPACE, Map.of("pod-security.kubernetes.io/enforce", "baseline"));

            Path fixture = Path.of(KubernetesGroveE2ETest.class.getResource("/kubernetes-fixture").toURI());
            Map<String, String> files = new LinkedHashMap<>();
            List<V1KeyToPath> paths = new ArrayList<>();
            try (var walk = Files.walk(fixture)) {
                for (Path file : walk.filter(Files::isRegularFile).toList()) {
                    String key = "file-" + files.size();
                    files.put(key, Files.readString(file));
                    paths.add(new V1KeyToPath().key(key).path(fixture.relativize(file).toString()));
                }
            }
            api.createNamespacedConfigMap(FIXTURE_NAMESPACE, new V1ConfigMap()
                .metadata(new V1ObjectMeta().name("fixture")).data(files)).execute();
            api.createNamespacedPod(FIXTURE_NAMESPACE, new V1Pod()
                .metadata(new V1ObjectMeta().name("git").labels(Map.of("app", "git")))
                .spec(new V1PodSpec()
                    .addContainersItem(new V1Container()
                        .name("git")
                        .image("docker.io/library/node:22-bookworm")
                        .command(List.of("sh", "/fixture/server.sh"))
                        .readinessProbe(new V1Probe().periodSeconds(2).httpGet(new V1HTTPGetAction()
                            .path("/fixture.git/info/refs?service=git-upload-pack").port(new IntOrString(8080))))
                        .addVolumeMountsItem(new V1VolumeMount().name("fixture").mountPath("/fixture")))
                    .addVolumesItem(new V1Volume().name("fixture")
                        .configMap(new V1ConfigMapVolumeSource().name("fixture").items(paths))))).execute();
            api.createNamespacedService(FIXTURE_NAMESPACE, new V1Service()
                .metadata(new V1ObjectMeta().name("git"))
                .spec(new V1ServiceSpec().selector(Map.of("app", "git"))
                    .addPortsItem(new V1ServicePort().port(8080)))).execute();
            await().atMost(Duration.ofMinutes(10)).pollInterval(POLL_INTERVAL).untilAsserted(() ->
                assertThat(api.readNamespacedPod("git", FIXTURE_NAMESPACE).execute().getStatus().getConditions())
                    .as("git server ready")
                    .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus())));
        }

        PodWatch watchPods() {
            return new PodWatch(api);
        }

        @Override
        public void close() {
            KubernetesClients.close(client);
        }
    }

    /** Samples the grove namespace's pods, since a plant pod is gone once its plant ends. */
    private static final class PodWatch implements AutoCloseable {

        private final Set<String> roles = ConcurrentHashMap.newKeySet();
        private final Set<String> privileged = ConcurrentHashMap.newKeySet();
        private final Queue<Exception> failures = new ConcurrentLinkedQueue<>();
        private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();

        PodWatch(CoreV1Api api) {
            sampler.scheduleWithFixedDelay(() -> {
                try {
                    api.listNamespacedPod(KubernetesPrerequisiteExtension.NAMESPACE).execute().getItems()
                        .forEach(this::see);
                } catch (Exception e) {
                    // Kept for the assertion: thrown out of here it would silently end the sampling.
                    failures.add(e);
                }
            }, 0, 200, TimeUnit.MILLISECONDS);
        }

        private void see(V1Pod pod) {
            Optional.ofNullable(pod.getMetadata().getLabels())
                .map(labels -> labels.get("orchard.org/role"))
                .ifPresent(roles::add);
            Stream.concat(pod.getSpec().getContainers().stream(),
                    Optional.ofNullable(pod.getSpec().getInitContainers()).stream().flatMap(List::stream))
                .filter(c -> c.getSecurityContext() != null
                    && Boolean.TRUE.equals(c.getSecurityContext().getPrivileged()))
                .forEach(c -> privileged.add(pod.getMetadata().getName() + "/" + c.getName()));
        }

        void assertNonePrivileged(String... expectedRoles) throws InterruptedException {
            // Not shutdownNow: interrupting a request under way would count as a failed sample.
            sampler.shutdown();
            assertThat(sampler.awaitTermination(30, TimeUnit.SECONDS)).as("sampler stopped").isTrue();
            assertThat(failures).as("failed samples").isEmpty();
            assertThat(roles).as("kinds of pod sampled").contains(expectedRoles);
            assertThat(privileged).as("privileged containers").isEmpty();
        }

        @Override
        public void close() {
            sampler.shutdownNow();
        }
    }

    private record Result(int exit, String out, String err) {}

    /** An exit code of -1 is an ssh that was still running after {@link #SSH_TIMEOUT}. */
    private record Bytes(int exit, byte[] out, byte[] err) {}

    private record Ssh(List<String> prefix, String alias) {

        /** Runs {@code command} with the file {@code stdin}, or with no input when it is null. */
        Bytes pipe(String command, Path stdin) throws Exception {
            Path out = Files.createTempFile(scratch, "ssh", ".out");
            Path err = Files.createTempFile(scratch, "ssh", ".err");
            ProcessBuilder ssh = command(command).redirectOutput(out.toFile()).redirectError(err.toFile());
            ssh.redirectInput(stdin == null ? Path.of("/dev/null").toFile() : stdin.toFile());
            int exit = await(ssh.start());
            return new Bytes(exit, Files.readAllBytes(out), Files.readAllBytes(err));
        }

        /** {@code yes | ssh <grove> command}: input that never ends. */
        int endlessInput(String command) throws Exception {
            List<Process> pipeline = ProcessBuilder.startPipeline(List.of(
                new ProcessBuilder("yes").redirectError(ProcessBuilder.Redirect.DISCARD),
                command(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)));
            try {
                return await(pipeline.getLast());
            } finally {
                pipeline.getFirst().destroyForcibly();
            }
        }

        private ProcessBuilder command(String command) {
            List<String> argv = new ArrayList<>(prefix);
            argv.add(alias);
            argv.add(command);
            return new ProcessBuilder(argv);
        }

        private static int await(Process process) throws InterruptedException {
            if (process.waitFor(SSH_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                return process.exitValue();
            }
            process.destroyForcibly().waitFor();
            return -1;
        }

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
