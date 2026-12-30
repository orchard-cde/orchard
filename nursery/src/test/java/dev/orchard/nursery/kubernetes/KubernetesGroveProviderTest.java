package dev.orchard.nursery.kubernetes;

import dev.orchard.nursery.woodshed.WoodshedSettings;
import com.google.gson.JsonParser;
import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.DevcontainerSeed;
import dev.orchard.core.model.DevfileSeed;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.FruitState;
import dev.orchard.core.model.LifecycleCommand;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.core.model.ProviderType;
import dev.orchard.core.model.RouteConnectionDetails;
import dev.orchard.core.model.Seed;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.harvest.DevcontainerParser;
import dev.orchard.harvest.DevfileParser;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.vine.ContainerExec;
import dev.orchard.vine.ExecTarget;
import dev.orchard.vine.KubernetesClients;
import dev.orchard.vine.PodRef;
import dev.orchard.vine.ShellQuote;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.models.V1ContainerState;
import io.kubernetes.client.openapi.models.V1ContainerStateWaiting;
import io.kubernetes.client.openapi.models.V1ContainerStatus;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaim;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1PodCondition;
import io.kubernetes.client.openapi.models.V1PodStatus;
import mockwebserver3.MockResponse;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.concurrent.TimeUnit;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

@Timeout(30)
class KubernetesGroveProviderTest {

    private static final String NS = "groves";
    private static final String IMAGE = "registry.example.com/builder:test";
    private static final String CLI_VERSION = "0.93.0";
    private static final SeedlingSpec SPEC = new SeedlingSpec("small", 2, 4096, 50, null);
    private static final DevcontainerSeed SEED = DevcontainerSeed.builder().image("alpine").build();
    private static final String LABEL = """
        [{"remoteUser":"vscode","postCreateCommand":{"a":"echo a","b":["echo","b c"]}},
         {"onCreateCommand":"make deps","updateContentCommand":"make","postStartCommand":"./serve",
          "remoteEnv":{"EDITOR":"vi","GONE":null}}]""";

    private final UUID providerId = UUID.randomUUID();
    private final UUID groveId = UUID.randomUUID();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    /** Every change to the API server's objects and every exec, in order. */
    private final List<String> journal = new CopyOnWriteArrayList<>();
    private final List<FakeApiServer.Exec> execs = new CopyOnWriteArrayList<>();

    /** The status the fake kubelet gives a new pod; null leaves it without one. */
    private volatile V1PodStatus kubeletStatus = ready();
    private volatile Predicate<RecordedRequest> refused = request -> false;
    private volatile int refusalCode = 403;
    /** Whether the namespace's admission lets a privileged pod in. */
    private volatile boolean admitsPrivileged;
    private volatile Function<RecordedRequest, MockResponse> failures = request -> null;
    private volatile String label = LABEL;
    /** Commands containing this exit 1. */
    private volatile String failing;
    /** What compose.sh prints. */
    private volatile String composed;
    /** What the pods' files hold, by path. */
    private final Map<String, String> files = new LinkedHashMap<>();

    private final FakeApiServer server = new FakeApiServer();
    private ApiClient client;
    private Thread kubelet;

    @TempDir
    Path home;

    @BeforeEach
    void start() throws IOException {
        server.start(request -> {
            requests.add(request.getMethod() + " " + request.getTarget());
            MockResponse failure = failures.apply(request);
            if (failure != null) {
                return failure;
            }
            if (refused.test(request)) {
                return FakeApiServer.status(refusalCode, "refused");
            }
            if (request.getUrl().queryParameter("dryRun") != null) {
                MockResponse answer = admitsPrivileged
                    ? new MockResponse.Builder().code(201).addHeader("Content-Type", "application/json")
                        .body(request.getBody().utf8()).build()
                    : FakeApiServer.status(422, "ValidatingAdmissionPolicy 'orchard-grove-baseline' denied request: privileged is forbidden");
                // So that the create after it has a fresh connection, which the transport never sends twice.
                return answer.newBuilder().addHeader("Connection", "close").build();
            }
            if (!request.getMethod().equals("GET")) {
                String path = request.getUrl().encodedPath().substring("/api/v1/namespaces/".length());
                if (request.getMethod().equals("POST")) {
                    path += "/" + JsonParser.parseString(request.getBody().utf8()).getAsJsonObject()
                        .getAsJsonObject("metadata").get("name").getAsString();
                }
                journal.add(request.getMethod() + " " + path);
            }
            return null;
        });
        server.shell = this::shell;
        client = KubernetesClients.create(server.kubeconfig(home));
        kubelet = Thread.ofVirtual().start(this::runKubelet);
    }

    @AfterEach
    void stop() throws InterruptedException {
        kubelet.interrupt();
        kubelet.join();
        KubernetesClients.close(client);
        server.close();
    }

    private FakeApiServer.Result shell(FakeApiServer.Exec exec) {
        execs.add(exec);
        journal.add("exec " + exec.pod() + " " + exec.command());
        if (failing != null && exec.command().contains(failing)) {
            return new FakeApiServer.Result(1, "");
        }
        String stdout = "";
        if (exec.command().startsWith("'sh' '/tmp/orchard/build.sh'")) {
            stdout = JsonMapper.shared().writeValueAsString(Map.of("label", label, "env", List.of("PATH=/bin"),
                "user", "root", "entrypoint", List.of(), "entrypointAndCmd", List.of("sleep", "1"))) + "\n";
        } else if (exec.command().startsWith("cat '")) {
            stdout = files.getOrDefault(exec.command().split("'")[1], "");
        } else if (exec.command().startsWith("'sh' '/tmp/orchard/compose.sh'")) {
            stdout = composed;
        } else if (exec.command().startsWith("'sh' '/tmp/orchard/unpack.sh'")) {
            stdout = "{\"rootDirs\":[\"etc\",\"proc\",\"usr\"]}\n";
        }
        return new FakeApiServer.Result(0, stdout);
    }

    private void runKubelet() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                V1PodStatus status = kubeletStatus;
                if (status != null) {
                    server.giveNewPodsStatus(status);
                }
                Thread.sleep(5);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static V1PodStatus ready() {
        return new V1PodStatus().phase("Running").podIP("10.1.2.3")
            .conditions(List.of(new V1PodCondition().type("Ready").status("True")));
    }

    private static V1PodStatus unschedulable() {
        return new V1PodStatus().phase("Pending")
            .conditions(List.of(new V1PodCondition().type("PodScheduled").status("False").reason("Unschedulable")
                .message("0/3 nodes are available: insufficient memory")))
            .initContainerStatuses(List.of(new V1ContainerStatus().name("buildkitd").state(new V1ContainerState()
                .waiting(new V1ContainerStateWaiting().reason("CrashLoopBackOff").message("no user namespace")))))
            .containerStatuses(List.of(new V1ContainerStatus().name("grove").state(new V1ContainerState()
                .waiting(new V1ContainerStateWaiting().reason("ImagePullBackOff").message("no such image")))));
    }

    /** Pending for good: the provider gives up at once, and reports the same reasons as on its timeout. */
    private static V1PodStatus failed() {
        return unschedulable().phase("Failed");
    }

    @Test
    void aMissingDevcontainerCliNamesTheBuilderImage() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        failing = "devcontainer --version";

        assertThatThrownBy(() -> provider.verifyDevcontainerCli(plot, CLI_VERSION))
            .hasMessageContaining("missing devcontainer CLI — check that the builder image can install packages");
    }

    private KubernetesGroveProvider provider(String storageClass) {
        return provider(new KubernetesConfig(NS, IMAGE, null, null, storageClass, null,
            null, null, null, null, null, null, null, null));
    }

    private KubernetesGroveProvider provider(KubernetesConfig config) {
        return provider(config, new WoodshedSettings(null, null, null, null));
    }

    private KubernetesGroveProvider provider(KubernetesConfig config, WoodshedSettings woodshed) {
        return new KubernetesGroveProvider(providerId, "k8s", config,
            new DevcontainerCliConfig(CLI_VERSION, 0, 0), new FruitGrower(), client, woodshed);
    }

    /** The defaults, but for the given timeouts in seconds. */
    private KubernetesGroveProvider withTimeouts(Integer ready, Integer setup, Integer build, Integer delete) {
        return provider(new KubernetesConfig(NS, IMAGE, null, null, null, null,
            ready, setup, build, delete, null, null, null, null));
    }

    private KubernetesGroveProvider provider() {
        return provider((String) null);
    }

    private static PodPlot draft(KubernetesGroveProvider provider, UUID groveId) {
        return (PodPlot) provider.reserve(groveId, SPEC);
    }

    private PodPlot planted(KubernetesGroveProvider provider) {
        PodPlot plot = (PodPlot) provider.plantSubstrate(draft(provider, groveId)).join();
        assertThat(plot.state()).isEqualTo(PlotState.ROOTED);
        return plot;
    }

    private Fruit grow(KubernetesGroveProvider provider, PodPlot plot, Seed seed) {
        return provider.growFruit(plot, Fruit.bud(groveId, plot.id(), seed)).join();
    }

    /** A planted plot with its grove pod running. */
    private PodPlot grown(KubernetesGroveProvider provider) {
        PodPlot plot = planted(provider);
        assertThat(grow(provider, plot, SEED).state()).isEqualTo(FruitState.RIPE);
        return plot;
    }

    private V1Pod pod(PodPlot plot) {
        return server.read("pods", plot.podName(), V1Pod.class);
    }

    private V1Pod plantPod(PodPlot plot) {
        return server.read("pods", plot.podName() + "-plant", V1Pod.class);
    }

    private V1PersistentVolumeClaim pvc(PodPlot plot) {
        return server.read("persistentvolumeclaims", plot.podName(), V1PersistentVolumeClaim.class);
    }

    private void deletePod(PodPlot plot) {
        server.remove("pods", plot.podName());
    }

    /** Answers the first {@code times} requests of {@code method} on {@code resource} with {@code response}. */
    private void fail(int times, String method, String resource, MockResponse response) {
        AtomicInteger left = new AtomicInteger(times);
        failures = request -> request.getMethod().equals(method) && request.getTarget().contains(resource)
            && request.getUrl().queryParameter("dryRun") == null && left.getAndDecrement() > 0 ? response : null;
    }

    private static MockResponse dropped() {
        return new MockResponse.Builder()
            .onResponseStart(new SocketEffect.CloseSocket(true, true, true)).build();
    }

    private long count(String method, String resource) {
        return requests.stream()
            .filter(r -> r.startsWith(method + " ") && r.contains(resource) && !r.contains("dryRun"))
            .count();
    }

    private FakeApiServer.Exec exec(String fragment) {
        return execs.stream().filter(e -> e.command().contains(fragment)).findFirst()
            .orElseThrow(() -> new AssertionError("no exec of " + fragment));
    }

    private static String script(String name) throws IOException {
        try (var in = KubernetesGroveProviderTest.class.getResourceAsStream("/kubernetes/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void assertStillWaiting(CompletableFuture<?> future) throws InterruptedException {
        Thread.sleep(300);
        assertThat(future).isNotDone();
    }

    private static String inPod(String command) {
        return ContainerExec.inPod().shell(command).commandLine();
    }

    @Test
    void aPodIsGivenTheConfiguredTimeToBecomeReady() {
        kubeletStatus = null;
        KubernetesGroveProvider provider = withTimeouts(1, null, null, null);

        // With the default of five minutes the class's timeout ends this test.
        assertThat(provider.plantSubstrate(draft(provider, groveId)).join().state()).isEqualTo(PlotState.BLIGHTED);
    }

    @Test
    void execsAreGivenTheConfiguredSetupAndBuildTimeouts() {
        KubernetesGroveProvider provider = withTimeouts(null, 11, 12, null);
        PodPlot plot = planted(provider);
        DevcontainerSeed seed = DevcontainerSeed.builder().image("alpine")
            .initializeCommand(new LifecycleCommand.Sequential(List.of("touch", "ready"))).build();

        assertThat(grow(provider, plot, seed).state()).isEqualTo(FruitState.RIPE);
        provider.ripenFruit(plot, Fruit.bud(groveId, plot.id(), seed)).join();

        assertThat(exec("'sh' '/tmp/orchard/setup-builder.sh'").timeoutSeconds()).isEqualTo(11);
        for (String command : List.of("sh '/tmp/orchard/initialize'", "-cf /out/workspace.tar",
            "'sh' '/tmp/orchard/build.sh'", "'sh' '/tmp/orchard/unpack.sh'", "sh /.orchard/on-create")) {
            assertThat(exec(command).timeoutSeconds()).as(command).isEqualTo(12);
        }
        assertThat(execs.stream().filter(e -> e.command().startsWith("sh /.orchard/post-start")))
            .hasSize(2)
            .allSatisfy(e -> assertThat(e.timeoutSeconds()).isEqualTo(12));
    }

    @Test
    void readingAComposeProjectIsGivenTheConfiguredSetupTimeout() {
        KubernetesGroveProvider provider = withTimeouts(null, 11, null, null);
        PodPlot plot = planted(provider);
        files.put(plot.workspacePath() + "/.devcontainer/devcontainer.json", COMPOSE_CONFIG);
        composed = "compose rejects the project";

        grow(provider, plot, composeSeed());

        assertThat(exec("'sh' '/tmp/orchard/compose.sh'").timeoutSeconds()).isEqualTo(11);
    }

    @Test
    void aDeletedPodIsGivenTheConfiguredTimeToGo() {
        KubernetesGroveProvider provider = withTimeouts(null, null, null, 1);
        PodPlot plot = grown(provider);
        // The plant pod is gone; the grove pod's delete is accepted and nothing happens.
        fail(2, "DELETE", "/pods/", FakeApiServer.status(200, "accepted"));

        assertThatThrownBy(() -> provider.dormant(plot).join())
            .hasStackTraceContaining("still exists");
    }

    @Test
    void aReadIsRepeatedAfterAServerErrorOrADroppedConnection() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);

        for (MockResponse failure : List.of(FakeApiServer.status(503, "unavailable"), dropped())) {
            fail(2, "GET", "/pods/", failure);
            assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.ROOTED);
        }
    }

    @Test
    void aReadIsGivenUpAfterFiveRepeats() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        requests.clear();
        fail(100, "GET", "/pods/", FakeApiServer.status(503, "unavailable"));

        assertThatThrownBy(() -> provider.inspect(plot).join()).hasMessageContaining("unavailable");
        assertThat(count("GET", "/pods/")).isEqualTo(6);
    }

    @Test
    void aThrottledCreateIsRepeated() {
        KubernetesGroveProvider provider = provider();
        fail(1, "POST", "/pods", FakeApiServer.status(429, "slow down"));

        planted(provider);

        assertThat(count("POST", "/pods")).isEqualTo(2);
    }

    @Test
    void aCreateIsNotRepeatedAfterAServerError() {
        assertCreateSentOnce(FakeApiServer.status(503, "unavailable"));
    }

    /** On a fresh connection; on a reused one the transport itself may send it again. */
    @Test
    void aCreateIsNotRepeatedAfterADroppedConnection() {
        assertCreateSentOnce(dropped());
    }

    private void assertCreateSentOnce(MockResponse failure) {
        KubernetesGroveProvider provider = provider();
        fail(1, "POST", "/persistentvolumeclaims", failure);

        assertThat(provider.plantSubstrate(draft(provider, groveId)).join().state()).isEqualTo(PlotState.BLIGHTED);
        assertThat(count("POST", "/persistentvolumeclaims")).isEqualTo(1);
    }

    @Test
    void aDeleteIsRepeatedAfterAServerError() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        fail(1, "DELETE", "/pods/", FakeApiServer.status(500, "unavailable"));

        provider.uproot(plot).join();

        assertThat(pod(plot)).isNull();
    }

    @Test
    void retryAfterIsHonoured() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        fail(1, "GET", "/pods/", FakeApiServer.status(429, "slow down").newBuilder()
            .addHeader("Retry-After", "1").build());
        long started = System.nanoTime();

        provider.inspect(plot).join();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
    }

    /** Waiting less than the server asked would only be refused again. */
    @Test
    void aWaitLongerThanTheBudgetIsNotStarted() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        requests.clear();
        fail(1, "GET", "/pods/", FakeApiServer.status(429, "slow down").newBuilder()
            .addHeader("Retry-After", "60").build());

        assertThatThrownBy(() -> provider.inspect(plot).join()).hasMessageContaining("slow down");
        assertThat(count("GET", "/pods/")).isEqualTo(1);
    }

    @Test
    void reserveDraftsAPodPlot() {
        PodPlot plot = draft(provider(), groveId);

        assertThat(plot.state()).isEqualTo(PlotState.GERMINATING);
        assertThat(plot.groveId()).isEqualTo(groveId);
        assertThat(plot.providerId()).isEqualTo(providerId);
        assertThat(plot.workspacePath()).isEqualTo(Path.of("/var/lib/orchard/workspaces/" + plot.id()));
        assertThat(plot.namespace()).isEqualTo(NS);
        assertThat(plot.podName()).isEqualTo("grove-" + plot.id());
        assertThat(plot.diskGb()).isEqualTo(50);
        assertThat(plot.spec()).isEqualTo(new ContainerSpec(2, 4096));
        assertThat(provider().type()).isEqualTo(ProviderType.KUBERNETES);
    }

    @Test
    void plantSubstrateCreatesTheVolumeAndAPlantPodWithItsTools() throws IOException {
        PodPlot plot = planted(provider("fast"));

        String plant = plot.podName() + "-plant";
        assertThat(journal).containsExactly(
            "POST " + NS + "/persistentvolumeclaims/" + plot.podName(),
            "POST " + NS + "/pods/" + plant,
            "exec " + plant + " mkdir -p /tmp/orchard && cat > '/tmp/orchard/setup-builder.sh'",
            "exec " + plant + " 'sh' '/tmp/orchard/setup-builder.sh' '" + CLI_VERSION + "'",
            "exec " + plant + " mkdir -p '/var/lib/orchard/workspaces/" + plot.id() + "'");
        assertThat(execs.getFirst().stdin()).isEqualTo(script("setup-builder.sh"));
        assertThat(execs.getFirst().namespace()).isEqualTo(NS);
        assertThat(pvc(plot).getSpec().getStorageClassName()).isEqualTo("fast");
        assertThat(pod(plot)).isNull();
        assertThat(plot.providerHandle()).isEqualTo(plot.podName());
    }

    @Test
    void aPlantFailsWhenTheBuildKitMirrorConfigMapIsNotInTheNamespace() {
        KubernetesGroveProvider provider = provider(
            new KubernetesConfig(NS, IMAGE, null, null, null, null, null, null, null, null, null, null, null, null),
            new WoodshedSettings("http://woodshed:5050", null, "woodshed-mirror", null));

        assertThatThrownBy(() -> provider.launch(draft(provider, groveId)))
            .hasMessageContaining("ConfigMap 'woodshed-mirror' does not exist in namespace '" + NS + "'");
        assertThat(server.created("pods")).as("no plant pod").isNull();
    }

    @Test
    void nothingIsPlantedWhereAPrivilegedPodWouldBeAdmitted() {
        admitsPrivileged = true;
        KubernetesGroveProvider provider = provider();

        assertThatThrownBy(() -> provider.launch(draft(provider, groveId)))
            .hasMessageContaining("'" + NS + "'")
            .hasMessageContaining("deploy/kubernetes/grove-admission-policy.yaml")
            .hasMessageContaining("orchard.org/groves=true");
        assertThat(journal).isEmpty();
    }

    @Test
    void nothingIsPlantedWhereOnlyAnotherRuleRefusesThePrivilegedPod() {
        refused = request -> request.getUrl().queryParameter("dryRun") != null;
        refusalCode = 422;
        KubernetesGroveProvider provider = provider();

        assertThatThrownBy(() -> provider.launch(draft(provider, groveId)))
            .hasMessageContaining("orchard-grove-baseline does not guard namespace '" + NS + "'");
        assertThat(journal).isEmpty();
    }

    @Test
    void aNamespaceThatEnforcesAStricterPodSecurityLevelIsNamedAsSuch() {
        failures = request -> request.getUrl().queryParameter("dryRun") != null
            ? FakeApiServer.status(403, "pods \"p\" is forbidden: violates PodSecurity \"baseline:latest\"")
            : null;
        KubernetesGroveProvider provider = provider();

        assertThatThrownBy(() -> provider.launch(draft(provider, groveId)))
            .hasMessageContaining("pod-security.kubernetes.io/enforce=privileged")
            .hasMessageNotContaining("RoleBindings");
        assertThat(journal).isEmpty();
    }

    @Test
    void aPlantAsksTheNamespaceForAPrivilegedPodWithoutCreatingIt() {
        planted(provider());

        assertThat(requests.getFirst()).startsWith("POST /api/v1/namespaces/" + NS + "/pods?").contains("dryRun=All");
    }

    @Test
    void aPlantRunsItsStepsInOrder() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        journal.clear();

        Fruit fruit = grow(provider, plot, DevcontainerSeed.builder().image("alpine")
            .initializeCommand(new LifecycleCommand.Sequential(List.of("touch", "ready"))).build());

        assertThat(fruit.state()).isEqualTo(FruitState.RIPE);
        assertThat(fruit.containerId()).isEqualTo(NS + "/" + plot.podName());
        assertThat(fruit.remoteUser()).isEqualTo("vscode");
        assertThat(fruit.workspaceFolder()).isEqualTo("/workspaces/" + plot.id());

        String grove = plot.podName();
        String plant = "exec " + grove + "-plant ";
        String run = "exec " + grove + " ";
        List<String> expected = List.of(
            plant + "mkdir -p /tmp/orchard && cat > '/tmp/orchard/initialize'",
            plant + logged("'/tmp/orchard/initialize'", "/tmp/orchard/initialize.log"),
            plant + pack(plot),
            plant + "mkdir -p /tmp/orchard && cat > '/tmp/orchard/build.sh'",
            plant + "'sh' '/tmp/orchard/build.sh' '/var/lib/orchard/workspaces/" + plot.id() + "' '/out'",
            plant + "mkdir -p /tmp/orchard && cat > '/tmp/orchard/unpack.sh'",
            plant + "'sh' '/tmp/orchard/unpack.sh' 'vscode' 'root'",
            plant + "cat > '/v/rootfs/.orchard/enter' && chmod 755 '/v/rootfs/.orchard/enter'",
            plant + "cat > '/v/rootfs/.orchard/defaults' && chmod 644 '/v/rootfs/.orchard/defaults'",
            plant + "cat > '/v/rootfs/.orchard/on-create' && chmod 644 '/v/rootfs/.orchard/on-create'",
            plant + "cat > '/v/rootfs/.orchard/update-content' && chmod 644 '/v/rootfs/.orchard/update-content'",
            plant + "cat > '/v/rootfs/.orchard/post-create' && chmod 644 '/v/rootfs/.orchard/post-create'",
            plant + "cat > '/v/rootfs/.orchard/post-start' && chmod 644 '/v/rootfs/.orchard/post-start'",
            "DELETE " + NS + "/pods/" + grove + "-plant",
            "PUT " + NS + "/persistentvolumeclaims/" + grove,
            "POST " + NS + "/pods/" + grove);
        assertThat(journal).startsWith(expected.toArray(String[]::new));
        List<String> after = journal.subList(expected.size(), journal.size());
        assertThat(after).hasSize(5).allSatisfy(entry -> assertThat(entry).startsWith(run));
        assertThat(after.get(0)).contains("'/.orchard/enter' '-u' 'root'", "safe.directory",
            "/workspaces/" + plot.id());
        assertThat(after.subList(1, 5)).containsExactly(run + hook("on-create"), run + hook("update-content"),
            run + hook("post-create"), run + hook("post-start"));
        assertThat(plantPod(plot)).isNull();
        assertThat(pod(plot)).isNotNull();
    }

    @Test
    void aPlantWritesTheEntryScriptItsDefaultsAndThePostStartScript() throws IOException {
        PodPlot plot = grown(provider());

        assertThat(exec("cat > '/v/rootfs/.orchard/enter'").stdin()).isEqualTo(script("enter.sh"));
        assertThat(exec("cat > '/v/rootfs/.orchard/defaults'").stdin()).isEqualTo("""
            orchard_user='vscode'
            orchard_workdir='/workspaces/%s'
            orchard_remote_env() {
            :
            export EDITOR='vi'
            unset GONE
            }
            """.formatted(plot.id()));
        assertThat(installed("on-create")).isEqualTo("#!/bin/sh\nset -e\n" + inPod("make deps") + "\n");
        assertThat(installed("update-content")).isEqualTo("#!/bin/sh\nset -e\n" + inPod("make") + "\n");
        assertThat(installed("post-create")).isEqualTo("""
            #!/bin/sh
            set -e
            pids=
            %s & pids="$pids $!"
            %s & pids="$pids $!"
            status=0
            for pid in $pids; do wait "$pid" || status=$?; done
            [ "$status" = 0 ]
            """.formatted(inPod("echo a"), inPod(ShellQuote.join(List.of("echo", "b c")))));
        assertThat(installed("post-start")).isEqualTo("#!/bin/sh\nset -e\n" + inPod("./serve") + "\n");
    }

    private String installed(String name) {
        return exec("cat > '/v/rootfs/.orchard/" + name + "'").stdin();
    }

    /** An exec's arguments travel in its URL, which proxies limit and log. */
    @Test
    void lifecycleCommandsAreSentOnStandardInputOnly() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        grow(provider, plot, DevcontainerSeed.builder().image("alpine")
            .initializeCommand(new LifecycleCommand.Sequential(List.of("touch", "ready"))).build());

        assertThat(exec("cat > '/tmp/orchard/initialize'").stdin())
            .isEqualTo("cd '/var/lib/orchard/workspaces/" + plot.id() + "' || exit\n(\n'touch' 'ready'\n) || exit\n");
        for (String command : List.of("ready", "make deps", "echo a", "./serve")) {
            assertThat(execs).noneMatch(e -> e.command().contains(command));
            assertThat(requests).noneMatch(request ->
                URLDecoder.decode(request, StandardCharsets.UTF_8).contains(command));
        }
    }

    /** Runs, in a local shell, the initializeCommand script of these parallel steps in {@code workspace}. */
    private int initialize(Path workspace, String... steps) throws IOException, InterruptedException {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        Map<String, List<String>> named = new LinkedHashMap<>();
        for (String step : steps) {
            named.put("step" + named.size(), List.of(step));
        }
        execs.clear();
        grow(provider, plot, DevcontainerSeed.builder().image("alpine")
            .initializeCommand(new LifecycleCommand.Parallel(named)).build());

        String script = exec("cat > '/tmp/orchard/initialize'").stdin()
            .replace(plot.workspacePath().toString(), workspace.toString());
        return new ProcessBuilder("sh", "-c", script).directory(home.toFile()).inheritIO().start().waitFor();
    }

    @Test
    void aFailingInitializeStepFailsTheScript() throws Exception {
        assertThat(initialize(home, "false && true", "touch later")).isNotZero();
        assertThat(home.resolve("later")).doesNotExist();
    }

    @Test
    void initializeStepsDoNotAffectEachOther() throws Exception {
        Path sub = Files.createDirectory(home.resolve("sub"));

        assertThat(initialize(home, "cd sub && exit 0", "touch here # the workspace")).isZero();
        assertThat(home.resolve("here")).exists();
        assertThat(sub.resolve("here")).doesNotExist();
    }

    /** A one-element command is a string in devcontainer.json, a longer one an argv. */
    @Test
    void anInitializeCommandArrayKeepsItsArguments() throws Exception {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        execs.clear();
        grow(provider, plot, DevcontainerSeed.builder().image("alpine")
            .initializeCommand(new LifecycleCommand.Sequential(
                List.of("sh", "-c", "printf '%s|' \"$@\" > out", "-", "a b", "$HOME", "c;d")))
            .build());

        String script = exec("cat > '/tmp/orchard/initialize'").stdin()
            .replace(plot.workspacePath().toString(), home.toString());
        assertThat(new ProcessBuilder("sh", "-c", script).inheritIO().start().waitFor()).isZero();
        assertThat(home.resolve("out")).hasContent("a b|$HOME|c;d|");
    }

    /** As under {@code devcontainer up}, a hook returns while what it started in the background runs on. */
    @Test
    void aHookReturnsWhileItsBackgroundProcessRuns() throws Exception {
        Path pid = home.resolve("pid");

        Result result = runHook("sleep 60 & echo $! > " + pid);

        ProcessHandle background = ProcessHandle.of(Long.parseLong(Files.readString(pid).trim())).orElseThrow();
        try {
            assertThat(result.status()).isZero();
            assertThat(background.isAlive()).isTrue();
        } finally {
            background.destroy();
        }
    }

    @Test
    void aFailingHookReportsItsStatusAndOutput() throws Exception {
        Result result = runHook("echo to-stdout; echo to-stderr >&2; exit 3");

        assertThat(result.status()).isEqualTo(3);
        assertThat(result.output()).contains("to-stdout", "to-stderr");
    }

    private record Result(int status, String output) {
    }

    /** Runs, in a local shell, the provider's post-start command on this script, reading it as an exec does. */
    private Result runHook(String content) throws Exception {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        execs.clear();
        grow(provider, plot, DevcontainerSeed.builder().image("alpine").build());
        String command = exec("sh /.orchard/post-start").command().replace("/.orchard", home.toString());
        Files.writeString(home.resolve("post-start"), content + "\n");

        Process process = new ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start();
        // To the end of the output, which is what holds an exec open.
        CompletableFuture<byte[]> output = CompletableFuture.supplyAsync(() -> {
            try {
                return process.getInputStream().readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        try {
            return new Result(process.waitFor(), new String(output.get(10, TimeUnit.SECONDS), StandardCharsets.UTF_8));
        } finally {
            process.descendants().forEach(ProcessHandle::destroy);
        }
    }

    private static String hook(String name) {
        return logged("/.orchard/" + name, "/.orchard/" + name + ".log");
    }

    /** The command that runs a script with its output kept in a file. */
    private static String logged(String script, String log) {
        String quoted = script.startsWith("'") ? "'" + log + "'" : log;
        return "sh " + script + " >" + quoted + " 2>&1 </dev/null || { status=$?; tail -c 65536 " + quoted
            + " >&2; exit $status; }";
    }

    @Test
    void theVolumeRecordsTheGrovePod() {
        PodPlot plot = grown(provider());

        assertThat(JsonParser.parseString(pvc(plot).getMetadata().getAnnotations().get("orchard.org/grove-pod")))
            .isEqualTo(server.created("pods"));
        assertThat(server.created("pods").toString()).contains("registry.k8s.io/pause", "rootfs/etc")
            .doesNotContain("privileged", "rootfs/proc");
    }

    private void assertRotsAndLeavesNoPlantPod(Seed seed) {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        journal.clear();

        assertThat(grow(provider, plot, seed).state()).isEqualTo(FruitState.ROTTED);
        assertThat(plantPod(plot)).isNull();
        assertThat(journal).contains("DELETE " + NS + "/pods/" + plot.podName() + "-plant");
    }

    @Test
    void aFailedBuildDeletesThePlantPodAndStartsNoGrovePod() {
        failing = "'sh' '/tmp/orchard/build.sh'";

        assertRotsAndLeavesNoPlantPod(SEED);
        assertThat(count("POST", "/pods")).isEqualTo(1);
    }

    @Test
    void whatAPodCannotGiveIsLeftOutOfThePod() {
        label = "[{\"id\":\"f:1\",\"privileged\":true,\"capAdd\":[\"SYS_ADMIN\"],"
            + "\"securityOpt\":[\"seccomp=unconfined\"],"
            + "\"mounts\":[\"type=bind,source=/var/run/docker.sock,target=/var/run/docker.sock\"]}]";

        PodPlot plot = grown(provider());

        assertThat(server.created("pods").toString())
            .doesNotContain("privileged", "SYS_ADMIN", "Unconfined", "hostPath", "docker.sock");
        assertThat(pod(plot)).isNotNull();
    }

    @Test
    void aFailedUnpackDeletesThePlantPod() {
        failing = "'sh' '/tmp/orchard/unpack.sh'";

        assertRotsAndLeavesNoPlantPod(SEED);
    }

    @Test
    void aFailingHookRotsTheFruit() {
        failing = hook("on-create");
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);

        assertThat(grow(provider, plot, SEED).state()).isEqualTo(FruitState.ROTTED);
        assertThat(execs).noneMatch(e -> e.command().equals(hook("post-start")));
    }

    @Test
    void aFailingHookDeletesTheGrovePodAndKeepsTheVolume() {
        failing = hook("on-create");
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);

        assertThat(grow(provider, plot, SEED).state()).isEqualTo(FruitState.ROTTED);
        assertThat(pod(plot)).isNull();
        assertThat(pvc(plot)).isNotNull();
    }

    @Test
    void anAbandonedPlantLeavesNoPlantPodAndKeepsTheVolume() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);

        provider.abandonPlant(plot);

        assertThat(plantPod(plot)).isNull();
        assertThat(pvc(plot)).isNotNull();
    }

    /** The exec only drops; why is on the pod, which is about to be deleted. */
    @Test
    void anEvictionIsLoggedAsTheReasonAPlantFailed() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        String plant = plot.podName() + "-plant";
        failing = "'sh' '/tmp/orchard/build.sh'";
        server.shell = exec -> {
            if (exec.command().startsWith(failing)) {
                server.put("pods", plant, plantPod(plot).status(new V1PodStatus().phase("Failed")
                    .reason("Evicted").message("Usage of EmptyDir volume \"out\" exceeds the limit \"100Gi\".")));
            }
            return shell(exec);
        };
        ByteArrayOutputStream logged = new ByteArrayOutputStream();
        PrintStream stderr = System.err;
        System.setErr(new PrintStream(logged, true, StandardCharsets.UTF_8));
        try {
            assertThat(grow(provider, plot, SEED).state()).isEqualTo(FruitState.ROTTED);
        } finally {
            System.setErr(stderr);
        }

        assertThat(logged.toString(StandardCharsets.UTF_8))
            .contains(plant + " was evicted: Usage of EmptyDir volume \"out\" exceeds the limit");
    }

    private static final String COMPOSE_CONFIG =
        "{\"dockerComposeFile\":\"compose.yml\",\"service\":\"app\",\"remoteUser\":\"dev\"}";

    private static DevcontainerSeed composeSeed() {
        return new DevcontainerParser().parseJson(COMPOSE_CONFIG).orElseThrow();
    }

    @Test
    void aComposeServiceIsBuiltFromACopyOfTheWorkspace() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        String workspace = plot.workspacePath().toString();
        files.put(workspace + "/.devcontainer/devcontainer.json", COMPOSE_CONFIG);
        composed = composed("\"build\":{\"context\":\"" + workspace + "\",\"dockerfile\":\"Dockerfile\"}");
        execs.clear();

        assertThat(grow(provider, plot, composeSeed()).state()).isEqualTo(FruitState.RIPE);

        String config = workspace + "/.devcontainer/devcontainer.json";
        FakeApiServer.Exec compose = exec("'sh' '/tmp/orchard/compose.sh'");
        assertThat(compose.command()).isEqualTo(
            "'sh' '/tmp/orchard/compose.sh' 'app' '" + workspace + "/.devcontainer/compose.yml'");
        assertThat(JsonMapper.shared().readTree(rewritten(config))).isEqualTo(JsonMapper.shared().readTree(
            "{\"remoteUser\":\"dev\",\"build\":{\"context\":\"..\",\"dockerfile\":\"../Dockerfile\"}}"));
        assertThat(exec("'sh' '/tmp/orchard/build.sh'").command()).isEqualTo(
            "'sh' '/tmp/orchard/build.sh' '" + workspace + "' '/out' '" + config + "'");
        // The grove gets the workspace as it was cloned.
        assertThat(execs.stream().map(FakeApiServer.Exec::command).toList())
            .containsSubsequence(pack(plot), "cat > '" + config + "'");
    }

    @Test
    void anInlineDockerfileIsWrittenBesideTheConfig() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        String workspace = plot.workspacePath().toString();
        files.put(workspace + "/.devcontainer.json", COMPOSE_CONFIG);
        composed = composed(
            "\"build\":{\"context\":\"" + workspace + "\",\"dockerfile_inline\":\"FROM alpine\"}");
        execs.clear();

        assertThat(grow(provider, plot, composeSeed()).state()).isEqualTo(FruitState.RIPE);

        assertThat(rewritten(workspace + "/orchard-inline.Dockerfile")).isEqualTo("FROM alpine");
        assertThat(JsonMapper.shared().readTree(rewritten(workspace + "/.devcontainer.json"))
            .path("build").path("dockerfile").asString()).isEqualTo("orchard-inline.Dockerfile");
    }

    /** {@code docker compose config}'s output for a project whose service app has these settings. */
    private static String composed(String service) {
        return "{\"name\":\"devcontainer\",\"services\":{\"app\":{" + service + "}}}\n";
    }

    /** As for a devcontainer.json that cannot be parsed, its own settings, such as remoteUser, go too. */
    @ParameterizedTest
    @ValueSource(strings = {
        // What compose says when it rejects a project.
        "env file /w/gone.env not found: stat /w/gone.env: no such file or directory",
        "",
        "{\"services\":{\"other\":{\"image\":\"x\"}}}",
        "{\"services\":{\"app\":{\"command\":null}}}",
        "{\"services\":{\"app\":{\"build\":{\"context\":\"/\",\"dockerfile\":\"/etc/Dockerfile\"}}}}",
    })
    void aComposeProjectWithNothingToBuildGrowsTheDefaultImage(String output) {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        String workspace = plot.workspacePath().toString();
        files.put(workspace + "/.devcontainer/devcontainer.json", COMPOSE_CONFIG);
        composed = output;
        execs.clear();

        assertThat(grow(provider, plot, composeSeed()).state()).isEqualTo(FruitState.RIPE);

        assertThat(exec("cat > '/tmp/orchard/devcontainer.json'").stdin())
            .isEqualTo("{\"image\":\"mcr.microsoft.com/devcontainers/base:ubuntu\"}");
        assertThat(exec("'sh' '/tmp/orchard/build.sh'").command())
            .endsWith("'" + workspace + "' '/out' '/tmp/orchard/devcontainer.json'");
        assertThat(execs).noneMatch(e -> e.command().startsWith("cat > '" + workspace));
    }

    @Test
    void anImageIsUsedWhereTheServicesBuildLeavesTheWorkspace() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        files.put(plot.workspacePath() + "/.devcontainer/devcontainer.json", COMPOSE_CONFIG);
        composed = composed("\"image\":\"app:1\",\"build\":{\"context\":\"/\"}");
        execs.clear();

        assertThat(grow(provider, plot, composeSeed()).state()).isEqualTo(FruitState.RIPE);

        assertThat(JsonMapper.shared().readTree(
            rewritten(plot.workspacePath() + "/.devcontainer/devcontainer.json")))
            .isEqualTo(JsonMapper.shared().readTree("{\"remoteUser\":\"dev\",\"image\":\"app:1\"}"));
    }

    /** What was written over {@code file}. */
    private String rewritten(String file) {
        return exec("cat > '" + file + "'").stdin();
    }

    private static String pack(PodPlot plot) {
        return "mkdir -p /out && tar -C '" + plot.workspacePath() + "' -cf /out/workspace.tar .";
    }

    @Test
    void aDevcontainerJsonOverAMebibyteRotsTheFruit() {
        String json = "{\"build\":{\"options\":[\"--network=host\"]}}";
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        files.put(plot.workspacePath() + "/.devcontainer/devcontainer.json", json + " ".repeat(1 << 20));
        execs.clear();

        assertThat(grow(provider, plot, new DevcontainerParser().parseJson(json).orElseThrow()).state())
            .isEqualTo(FruitState.ROTTED);
        assertThat(execs).noneMatch(e -> e.command().startsWith("cat > '" + plot.workspacePath()));
    }

    @Test
    void buildOptionsAPodCannotGiveAreDroppedFromACopysConfig() {
        String json = "{\"build\":{\"dockerfile\":\"Dockerfile\",\"options\":[\"--network=host\",\"--label=a\","
            + "\"--allow\",\"network.host\",\"--security-opt=seccomp=unconfined\",\"--network=none\"]}}";
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        String workspace = plot.workspacePath().toString();
        files.put(workspace + "/.devcontainer/devcontainer.json", json);
        execs.clear();

        assertThat(grow(provider, plot, new DevcontainerParser().parseJson(json).orElseThrow()).state())
            .isEqualTo(FruitState.RIPE);

        String config = workspace + "/.devcontainer/devcontainer.json";
        assertThat(JsonMapper.shared().readTree(rewritten(config))
            .path("build").path("options").toString()).isEqualTo("[\"--label=a\",\"--network=none\"]");
        assertThat(exec("'sh' '/tmp/orchard/build.sh'").command()).endsWith("'/out' '" + config + "'");
    }

    /** The legacy form, whose build settings are the config's own. */
    @Test
    void buildOptionsOfAConfigWithNoBuildObjectAreDroppedToo() {
        String json = "{\"dockerFile\":\"Dockerfile\",\"options\":[\"--network=host\",\"--label=a\"]}";
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        files.put(plot.workspacePath() + "/.devcontainer/devcontainer.json", json);
        execs.clear();

        assertThat(grow(provider, plot, new DevcontainerParser().parseJson(json).orElseThrow()).state())
            .isEqualTo(FruitState.RIPE);

        var config = JsonMapper.shared().readTree(
            rewritten(plot.workspacePath() + "/.devcontainer/devcontainer.json"));
        assertThat(config.path("options").toString()).isEqualTo("[\"--label=a\"]");
        assertThat(config.path("dockerFile").asString()).isEqualTo("Dockerfile");
        assertThat(config.has("build")).isFalse();
    }

    /** An Error is no Exception, and must not leave the plant's pods behind either. */
    @Test
    void anErrorWhileGrowingRotsTheFruitAndDeletesThePlantPods() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        AtomicInteger left = new AtomicInteger(1);
        client.setHttpClient(client.getHttpClient().newBuilder().addInterceptor(chain -> {
            if (chain.request().method().equals("POST") && chain.request().url().encodedPath().endsWith("/pods")
                    && left.getAndDecrement() > 0) {
                throw new StackOverflowError("deep");
            }
            return chain.proceed(chain.request());
        }).build());

        assertThat(grow(provider, plot, SEED).state()).isEqualTo(FruitState.ROTTED);
        assertThat(plantPod(plot)).isNull();
    }

    private static DevfileSeed devfileSeed() {
        return new DevfileParser().parseYaml("""
            schemaVersion: 2.2.0
            components:
              - name: tools
                container:
                  image: alpine
                  env: [{name: A, value: "1"}]
            commands:
              - id: before
                exec: {component: tools, commandLine: make prepare}
              - id: after
                exec: {component: tools, commandLine: make serve}
            events:
              preStart: [before]
              postStart: [after]
            """).orElseThrow();
    }

    @Test
    void aDevfileIsBuiltFromAConfigOutsideTheWorkspace() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        String workspace = plot.workspacePath().toString();
        execs.clear();

        Fruit fruit = grow(provider, plot, devfileSeed());

        assertThat(fruit.state()).isEqualTo(FruitState.RIPE);
        assertThat(fruit.workspaceFolder()).isEqualTo("/projects");
        assertThat(fruit.remoteUser()).isNull();
        assertThat(exec("cat > '/tmp/orchard/initialize'").stdin()).contains("make prepare");
        assertThat(exec("cat > '/tmp/orchard/devcontainer.json'").stdin()).isEqualTo("{\"image\":\"alpine\"}");
        assertThat(exec("'sh' '/tmp/orchard/build.sh'").command()).isEqualTo("'sh' '/tmp/orchard/build.sh' '"
            + workspace + "' '/out' '/tmp/orchard/devcontainer.json'");
        List<String> commands = execs.stream().map(FakeApiServer.Exec::command).toList();
        assertThat(commands).containsSubsequence(
            logged("'/tmp/orchard/initialize'", "/tmp/orchard/initialize.log"), pack(plot),
            exec("'sh' '/tmp/orchard/build.sh'").command());
        assertThat(installed("post-start")).isEqualTo("#!/bin/sh\nset -e\n" + inPod("make serve") + "\n");
        assertThat(commands).contains(hook("post-start")).noneMatch(c -> c.contains("cat > '" + workspace));
        assertThat(pod(plot).getSpec().getContainers().getFirst().getVolumeMounts())
            .anyMatch(m -> m.getMountPath().equals("/projects") && m.getSubPath().equals("workspace"));
    }

    @Test
    void theHostIsThePlantPodUntilTheGrovePodExists() throws Exception {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        var host = provider.host(plot);

        host.execute("one");
        grow(provider, plot, SEED);
        host.execute("two", "secret".getBytes(StandardCharsets.UTF_8), 10);
        host.executeStreaming("three", line -> { }, 10);

        assertThat(List.of(exec("one").pod(), exec("two").pod(), exec("three").pod()))
            .containsExactly(plot.podName() + "-plant", plot.podName(), plot.podName());
        assertThat(exec("two").stdin()).isEqualTo("secret");
        assertThat(provider.workspacePath(plot)).isEqualTo(plot.workspacePath().toString());
    }

    @Test
    void theExecTargetIsTheGrovePodItself() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = draft(provider, groveId);

        ExecTarget target = provider.execTarget(plot);

        assertThat(target.runtime()).isNull();
        assertThat(target.containerExec("anything").shell("id").argv())
            .containsExactly("/.orchard/enter", "/bin/sh", "-c", "id");
    }

    @Test
    void theVineRunsThroughTheEntryScriptInTheGrovePod() throws Exception {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);

        provider.vine(plot.withRemoteUser("vscode")).commands().execute("whoami");

        FakeApiServer.Exec exec = exec("whoami");
        assertThat(exec.pod()).isEqualTo(plot.podName());
        assertThat(exec.command()).isEqualTo("'/.orchard/enter' '-u' 'vscode' '/bin/sh' '-c' 'whoami'");
    }

    @Test
    void ripenRunsThePostStartScriptAndToleratesItsFailure() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        Fruit picked = Fruit.bud(groveId, plot.id(), SEED).withState(FruitState.PICKED);

        for (String broken : new String[] {null, hook("post-start")}) {
            failing = broken;
            execs.clear();

            assertThat(provider.ripenFruit(plot, picked).join().state()).isEqualTo(FruitState.RIPE);
            assertThat(execs).extracting(FakeApiServer.Exec::command).containsExactly(hook("post-start"));
        }
    }

    @Test
    void pickAndCompostHaveNoEngineToCall() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        Fruit fruit = Fruit.bud(groveId, plot.id(), SEED).withState(FruitState.RIPE);
        requests.clear();

        assertThat(provider.pickFruit(plot, fruit).join().state()).isEqualTo(FruitState.PICKED);
        provider.compostFruit(plot, fruit).join();
        assertThat(requests).isEmpty();
    }

    @Test
    void plantBlightsWithClusterReasonWhenThePodCannotStart() {
        kubeletStatus = failed();
        KubernetesGroveProvider provider = provider("fast");

        assertThat(provider.plantSubstrate(draft(provider, groveId)).join().state()).isEqualTo(PlotState.BLIGHTED);
        assertThatThrownBy(() -> provider.launch(draft(provider, groveId)))
            .hasMessageContaining("Unschedulable")
            .hasMessageContaining("insufficient memory")
            .hasMessageContaining("CrashLoopBackOff")
            .hasMessageContaining("ImagePullBackOff")
            .hasMessageNotContaining("storageClass");
    }

    @Test
    void plantWaitsForThePodToBecomeReady() throws InterruptedException {
        kubeletStatus = null;
        KubernetesGroveProvider provider = provider();
        var planting = provider.plantSubstrate(draft(provider, groveId));
        assertStillWaiting(planting);

        kubeletStatus = ready();

        assertThat(planting.join().state()).isEqualTo(PlotState.ROOTED);
    }

    /** Why the grove pod, which mounts the volume, does not start again. */
    private Throwable restartFailure(String storageClass) {
        KubernetesGroveProvider provider = provider(storageClass);
        PodPlot plot = grown(provider);
        server.event("PersistentVolumeClaim", plot.podName(), "ProvisioningFailed", "volume plugin exploded");
        server.event("PersistentVolumeClaim", "another-claim", "ProvisioningFailed", "another grove's trouble");
        server.event("Pod", plot.podName(), "Scheduled", "not a volume event");
        deletePod(plot);
        kubeletStatus = failed();
        requests.clear();
        return catchThrowable(() -> provider.water(plot).join());
    }

    @Test
    void aVolumeThatCannotBeProvisionedIsExplained() {
        assertThat(restartFailure("fast"))
            .hasMessageContaining("volume plugin exploded")
            .satisfies(e -> assertThat(e.getMessage())
                .doesNotContain("another grove's trouble", "not a volume event", "storageClass"));
        assertThat(requests).anySatisfy(request -> assertThat(URLDecoder.decode(request, StandardCharsets.UTF_8))
            .contains("/events?fieldSelector=involvedObject.kind=PersistentVolumeClaim,involvedObject.name=grove-"));
    }

    @Test
    void aMissingDefaultStorageClassIsNamed() {
        assertThat(restartFailure(null))
            .hasMessageContaining("'storageClass'")
            .hasMessageContaining("default StorageClass");
    }

    @Test
    void inspectReadyGrovePodIsRooted() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        execs.clear();

        assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.ROOTED);
        assertThat(execs).isEmpty();
    }

    @Test
    void inspectUnreadyFailedOrMissingPodWithPvcIsDormant() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        V1Pod pod = pod(plot);

        for (V1PodStatus status : List.of(unschedulable(), ready().phase("Failed"))) {
            server.put("pods", plot.podName(), pod.status(status));
            assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
        }
        deletePod(plot);
        assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void inspectMissingPvcIsWithered() {
        KubernetesGroveProvider provider = provider();

        assertThat(provider.inspect(draft(provider, groveId)).join().state()).isEqualTo(PlotState.WITHERED);
    }

    @Test
    void inspectApiErrorThrows() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        refusalCode = 500;
        for (String resource : List.of("/persistentvolumeclaims", "/pods")) {
            refused = request -> request.getTarget().contains(resource);

            assertThatThrownBy(() -> provider.inspect(plot).join()).as(resource).hasMessageContaining("refused");
        }
    }

    @Test
    void dormantKeepsPvc() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);

        assertThat(provider.dormant(plot).join().state()).isEqualTo(PlotState.DORMANT);
        assertThat(pod(plot)).isNull();
        assertThat(pvc(plot)).isNotNull();
    }

    /** A stop may arrive while a plant's pods are still there, holding the plot's size. */
    @Test
    void dormantDeletesThePlantPodToo() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);

        provider.dormant(plot).join();

        assertThat(plantPod(plot)).isNull();
    }

    @Test
    void theGrovePodIsRecordedAgainWhenTheClaimChangedUnderneath() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        requests.clear();
        fail(1, "PUT", "/persistentvolumeclaims", FakeApiServer.status(409, "the object has been modified"));

        assertThat(grow(provider, plot, SEED).state()).isEqualTo(FruitState.RIPE);
        assertThat(count("PUT", "/persistentvolumeclaims")).isEqualTo(2);
        assertThat(count("GET", "/persistentvolumeclaims")).isEqualTo(2);
        assertThat(pvc(plot).getMetadata().getAnnotations()).containsKey("orchard.org/grove-pod");
    }

    @Test
    void aClaimThatKeepsChangingIsGivenUpOn() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        fail(100, "PUT", "/persistentvolumeclaims", FakeApiServer.status(409, "the object has been modified"));

        assertThat(grow(provider, plot, SEED).state()).isEqualTo(FruitState.ROTTED);
        assertThat(count("PUT", "/persistentvolumeclaims")).isEqualTo(5);
    }

    @Test
    void dormantWaitsUntilThePodIsGone() throws InterruptedException {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        server.hold("pods", plot.podName());
        var stopping = provider.dormant(plot);
        assertStillWaiting(stopping);

        deletePod(plot);

        assertThat(stopping.join().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void waterReplacesAnyLeftoverPodWithTheRecordedOne() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        var recorded = server.created("pods");

        for (boolean leftover : new boolean[] {true, false}) {
            if (!leftover) {
                deletePod(plot);
            }
            journal.clear();

            PodPlot watered = (PodPlot) provider.water(plot.withState(PlotState.DORMANT)).join();

            assertThat(watered.state()).isEqualTo(PlotState.ROOTED);
            assertThat(journal).containsExactly("DELETE " + NS + "/pods/" + plot.podName(),
                "POST " + NS + "/pods/" + plot.podName());
            assertThat(server.created("pods")).isEqualTo(recorded);
        }
    }

    @Test
    void waterFailsNamingThePlotWhenNoPodIsRecorded() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        PodPlot unplanted = draft(provider, groveId);

        for (PodPlot without : List.of(plot, unplanted)) {
            assertThatThrownBy(() -> provider.water(without).join())
                .hasMessageContaining(without.id().toString())
                .hasMessageContaining("volume");
            assertThat(pod(without)).isNull();
        }
    }

    @Test
    void uprootDeletesEveryPodAndTheVolume() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        server.put("pods", plot.podName() + "-plant",
            new V1Pod().metadata(new V1ObjectMeta().name(plot.podName() + "-plant")));
        journal.clear();

        provider.uproot(plot).join();

        assertThat(journal).containsExactlyInAnyOrder(
            "DELETE " + NS + "/pods/" + plot.podName(),
            "DELETE " + NS + "/pods/" + plot.podName() + "-plant",
            "DELETE " + NS + "/persistentvolumeclaims/" + plot.podName());
        assertThat(pod(plot)).isNull();
        assertThat(plantPod(plot)).isNull();
        assertThat(pvc(plot)).isNull();
    }

    @Test
    void uprootSucceedsWhenNothingExists() {
        KubernetesGroveProvider provider = provider();

        provider.uproot(draft(provider, groveId)).join();
    }

    @Test
    void uprootWaitsUntilTheVolumeIsGone() throws InterruptedException {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = grown(provider);
        server.hold("persistentvolumeclaims", plot.podName());
        var uprooting = provider.uproot(plot);
        assertStillWaiting(uprooting);

        server.remove("persistentvolumeclaims", plot.podName());

        uprooting.join();
    }

    @Test
    void forbiddenExecNamesTheNamespace() {
        KubernetesGroveProvider provider = provider();
        refused = request -> request.getTarget().contains("/exec?");

        assertThatThrownBy(() -> provider.launch(draft(provider, groveId)))
            .hasMessageContaining("RoleBindings to the chart's ClusterRoles")
            .hasMessageContaining("groves.enabled=true")
            .hasMessageContaining("groves.namespaces (name: " + NS + ")")
            .hasMessageContaining("by hand")
            .hasMessageContaining("pods/exec");
    }

    @Test
    void forbiddenNamesTheNamespace() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = draft(provider, groveId);
        refused = request -> true;

        for (ThrowingCallable call : List.<ThrowingCallable>of(
            () -> provider.launch(plot),
            () -> provider.inspect(plot).join(),
            () -> provider.water(plot).join(),
            () -> provider.dormant(plot).join(),
            () -> provider.uproot(plot).join())) {
            assertThatThrownBy(call)
                .hasMessageContaining("'" + NS + "'")
                .hasMessageContaining("groves.enabled");
        }
    }

    @Test
    void availableWhenPodsCanBeListedInTheNamespace() {
        assertThat(provider().isAvailable()).isTrue();
        refused = request -> request.getTarget().contains("/" + NS + "/");
        assertThat(provider().isAvailable()).isFalse();
    }

    @Test
    void theRouteNamesThePodAndTheFruitsUserAndFolder() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = draft(provider, groveId);
        Fruit fruit = Fruit.bud(groveId, plot.id(), SEED).withRemoteEnv("/w", "vscode");

        assertThat(provider.route(plot, fruit))
            .isEqualTo(new RouteConnectionDetails.Pod(NS, plot.podName(), "vscode", "/w"));
    }
}
