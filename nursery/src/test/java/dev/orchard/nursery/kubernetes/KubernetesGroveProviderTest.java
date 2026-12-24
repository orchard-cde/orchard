package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.core.model.ProviderType;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.nursery.ContainerAccess;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.PodCommandRunner;
import dev.orchard.vine.PodExec;
import dev.orchard.vine.PodRef;
import com.google.gson.JsonParser;
import dev.orchard.vine.KubernetesClients;
import org.springframework.beans.BeanUtils;
import io.kubernetes.client.custom.Quantity;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.models.V1ContainerState;
import io.kubernetes.client.openapi.models.V1ContainerStateWaiting;
import io.kubernetes.client.openapi.models.V1ContainerStatus;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaim;
import io.kubernetes.client.openapi.models.V1PodCondition;
import io.kubernetes.client.openapi.models.V1Pod;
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

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class KubernetesGroveProviderTest {

    private static final String NS = "groves";
    private static final String IMAGE = "ghcr.io/orchard-cde/grove-host:test";
    private static final SeedlingSpec SPEC = new SeedlingSpec("small", 2, 4096, 50, null);

    private final UUID providerId = UUID.randomUUID();
    private final UUID groveId = UUID.randomUUID();
    private final List<String> commands = new CopyOnWriteArrayList<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();

    /** The status the fake kubelet gives a new pod; null leaves it without one. */
    private volatile V1PodStatus kubeletStatus = ready();
    private volatile String runningContainers = "abc123\n";
    private volatile Predicate<RecordedRequest> refused = request -> false;
    private volatile int refusalCode = 403;
    private volatile Function<RecordedRequest, MockResponse> failures = request -> null;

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
            return refused.test(request) ? FakeApiServer.status(refusalCode, "refused") : null;
        });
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
        return new V1PodStatus().phase("Running")
            .conditions(List.of(new V1PodCondition().type("Ready").status("True")));
    }

    private static V1PodStatus unschedulable() {
        return new V1PodStatus().phase("Pending")
            .conditions(List.of(new V1PodCondition().type("PodScheduled").status("False").reason("Unschedulable")
                .message("0/3 nodes are available: insufficient memory")))
            .containerStatuses(List.of(new V1ContainerStatus().name("grove").state(new V1ContainerState()
                .waiting(new V1ContainerStateWaiting().reason("ImagePullBackOff").message("no such image")))));
    }

    private final CommandRunner runner = new CommandRunner() {
        @Override
        public String execute(String command) {
            commands.add(command);
            return command.startsWith("docker ps") ? runningContainers : "";
        }

        @Override
        public String execute(String command, long timeoutSeconds) {
            return execute(command);
        }

        @Override
        public void executeStreaming(String command, Consumer<String> lineConsumer, long timeoutSeconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<String> readFile(String remotePath) {
            return Optional.empty();
        }
    };

    private KubernetesGroveProvider provider(String storageClass) {
        return withRunners(
            new KubernetesConfig(NS, IMAGE, storageClass, null), pod -> runner,
            Duration.ofSeconds(1));
    }

    /** The provider with its exec runner and ready timeout replaced, through its private constructor. */
    private KubernetesGroveProvider withRunners(KubernetesConfig config, Function<PodRef, CommandRunner> runners,
                                                Duration readyTimeout) {
        try {
            return BeanUtils.instantiateClass(KubernetesGroveProvider.class.getDeclaredConstructor(UUID.class,
                    String.class, KubernetesConfig.class, FruitGrower.class, ApiClient.class, Function.class,
                    Duration.class, Duration.class, Duration.class),
                providerId, "k8s", config, new FruitGrower(), client, runners, readyTimeout,
                Duration.ofSeconds(1), Duration.ofMillis(10));
        } catch (NoSuchMethodException e) {
            throw new AssertionError(e);
        }
    }

    private KubernetesGroveProvider provider() {
        return provider(null);
    }

    private static PodPlot draft(KubernetesGroveProvider provider, UUID groveId) {
        return (PodPlot) provider.reserve(groveId, SPEC);
    }

    private PodPlot planted(KubernetesGroveProvider provider) {
        PodPlot plot = (PodPlot) provider.plantSubstrate(draft(provider, groveId)).join();
        assertThat(plot.state()).isEqualTo(PlotState.ROOTED);
        return plot;
    }

    private V1Pod pod(PodPlot plot) {
        return server.read("pods", plot.podName(), V1Pod.class);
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
            && left.getAndDecrement() > 0 ? response : null;
    }

    private static MockResponse dropped() {
        return new MockResponse.Builder()
            .onResponseStart(new SocketEffect.CloseSocket(true, true, true)).build();
    }

    private long count(String method, String resource) {
        return requests.stream().filter(r -> r.startsWith(method + " ") && r.contains(resource)).count();
    }

    @Test
    void aReadIsRepeatedAfterAServerErrorOrADroppedConnection() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);

        for (MockResponse failure : List.of(FakeApiServer.status(503, "unavailable"), dropped())) {
            fail(2, "GET", "/pods/", failure);
            assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.ROOTED);
        }
    }

    @Test
    void aReadIsGivenUpAfterFiveRepeats() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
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
        PodPlot plot = planted(provider);
        fail(1, "DELETE", "/pods/", FakeApiServer.status(500, "unavailable"));

        provider.uproot(plot).join();

        assertThat(pod(plot)).isNull();
    }

    @Test
    void retryAfterIsHonoured() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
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
        PodPlot plot = planted(provider);
        requests.clear();
        fail(1, "GET", "/pods/", FakeApiServer.status(429, "slow down").newBuilder()
            .addHeader("Retry-After", "60").build());

        assertThatThrownBy(() -> provider.inspect(plot).join()).hasMessageContaining("slow down");
        assertThat(count("GET", "/pods/")).isEqualTo(1);
    }

    @Test
    void reserveDraftsADockerPodPlot() {
        PodPlot plot = draft(provider(), groveId);

        assertThat(plot.state()).isEqualTo(PlotState.GERMINATING);
        assertThat(plot.groveId()).isEqualTo(groveId);
        assertThat(plot.providerId()).isEqualTo(providerId);
        assertThat(plot.runtime()).isEqualTo(ContainerRuntime.DOCKER);
        assertThat(plot.workspacePath()).isEqualTo(Path.of("/var/lib/orchard/workspaces/" + plot.id()));
        assertThat(plot.namespace()).isEqualTo(NS);
        assertThat(plot.podName()).isEqualTo("grove-" + plot.id());
        assertThat(plot.diskGb()).isEqualTo(50);
        assertThat(plot.spec()).isEqualTo(new ContainerSpec(2, 4096));
        assertThat(provider().type()).isEqualTo(ProviderType.KUBERNETES);
    }

    @Test
    void plantCreatesPvcAndPrivilegedPod() {
        PodPlot plot = planted(provider());

        Map<String, String> labels = Map.of("orchard.dev/grove-id", groveId.toString(),
            "orchard.dev/plot-id", plot.id().toString(), "orchard.dev/provider-id", providerId.toString());
        V1PersistentVolumeClaim claim = pvc(plot);
        assertThat(claim.getMetadata().getLabels()).containsAllEntriesOf(labels);
        assertThat(claim.getSpec().getAccessModes()).containsExactly("ReadWriteOnce");
        assertThat(claim.getSpec().getResources().getRequests()).containsExactly(
            Map.entry("storage", new Quantity("50Gi")));
        assertThat(claim.getSpec().getStorageClassName()).isNull();

        V1Pod pod = pod(plot);
        assertThat(pod.getMetadata().getName()).isEqualTo("grove-" + plot.id());
        assertThat(pod.getMetadata().getLabels()).containsAllEntriesOf(labels);
        assertThat(pod.getSpec().getRestartPolicy()).isEqualTo("Never");
        assertThat(pod.getSpec().getAutomountServiceAccountToken()).isFalse();
        assertThat(pod.getSpec().getContainers()).hasSize(1);
        var container = pod.getSpec().getContainers().getFirst();
        assertThat(container.getImage()).isEqualTo(IMAGE);
        assertThat(container.getCommand()).isNullOrEmpty();
        assertThat(container.getArgs()).isNullOrEmpty();
        assertThat(container.getSecurityContext().getPrivileged()).isTrue();
        Map<String, Quantity> resources = Map.of("cpu", new Quantity("2"), "memory", new Quantity("4096Mi"));
        assertThat(container.getResources().getRequests()).isEqualTo(resources);
        assertThat(container.getResources().getLimits()).isEqualTo(resources);
        assertThat(container.getReadinessProbe().getExec().getCommand()).containsExactly("docker", "info");
        assertThat(container.getVolumeMounts())
            .extracting(m -> m.getSubPath() + ":" + m.getMountPath())
            .containsExactly("workspaces:/var/lib/orchard/workspaces", "docker:/var/lib/docker");
        assertThat(container.getVolumeMounts())
            .allSatisfy(m -> assertThat(m.getName()).isEqualTo(pod.getSpec().getVolumes().getFirst().getName()));
        assertThat(pod.getSpec().getVolumes().getFirst().getPersistentVolumeClaim().getClaimName())
            .isEqualTo(plot.podName());

        assertThat(commands).containsExactly("mkdir -p '/var/lib/orchard/workspaces/" + plot.id() + "'");
        assertThat(plot.providerHandle()).isEqualTo(plot.podName());
    }

    @Test
    void plantSetsTheConfiguredStorageClass() {
        assertThat(pvc(planted(provider("fast"))).getSpec().getStorageClassName()).isEqualTo("fast");
    }

    @Test
    void plantBlightsWithClusterReasonWhenPodStaysPending() {
        kubeletStatus = unschedulable();
        KubernetesGroveProvider provider = provider("fast");

        assertThat(provider.plantSubstrate(draft(provider, groveId)).join().state()).isEqualTo(PlotState.BLIGHTED);

        PodPlot plot = draft(provider, groveId);
        server.event("PersistentVolumeClaim", plot.podName(), "ProvisioningFailed", "volume plugin exploded");
        server.event("PersistentVolumeClaim", "another-claim", "ProvisioningFailed", "another grove's trouble");
        server.event("Pod", plot.podName(), "Scheduled", "not a volume event");
        assertThatThrownBy(() -> provider.launch(plot))
            .hasMessageContaining("Unschedulable")
            .hasMessageContaining("insufficient memory")
            .hasMessageContaining("ImagePullBackOff")
            .hasMessageContaining("volume plugin exploded")
            .hasMessageNotContaining("another grove's trouble")
            .hasMessageNotContaining("not a volume event")
            .hasMessageNotContaining("storageClass");
    }

    @Test
    void plantFailsAtOnceWhenThePodFails() {
        kubeletStatus = new V1PodStatus().phase("Failed").reason("Evicted");
        KubernetesGroveProvider provider = withRunners(
            new KubernetesConfig(NS, IMAGE, null, null), pod -> runner,
            Duration.ofMinutes(5));

        assertThatThrownBy(() -> provider.launch(draft(provider, groveId))).hasMessageContaining("Evicted");
    }

    @Test
    void plantFailsNamingStorageClassWhenNoneAndNoDefault() {
        kubeletStatus = unschedulable();
        KubernetesGroveProvider provider = provider();

        assertThatThrownBy(() -> provider.launch(draft(provider, groveId)))
            .hasMessageContaining("'storageClass'")
            .hasMessageContaining("default StorageClass");
    }

    @Test
    void inspectReadyPodWithRunningFruitIsRooted() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);

        assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.ROOTED);
        assertThat(commands).contains("docker ps -q --filter 'label=orchard.plot.id=" + plot.id() + "'");
    }

    @Test
    void inspectReadyPodWithoutRunningFruitIsDormant() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        runningContainers = "";

        assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void inspectUnreadyPodIsDormant() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        deletePod(plot);
        server.put("pods", plot.podName(),
            new V1Pod().metadata(new V1ObjectMeta().name(plot.podName())).status(unschedulable()));

        assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void inspectFailedPodWithPvcIsDormant() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        V1Pod failed = pod(plot);
        failed.setStatus(ready().phase("Failed"));
        server.put("pods", plot.podName(), failed);

        assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void inspectMissingPodWithPvcIsDormant() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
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
        PodPlot plot = planted(provider);
        refusalCode = 500;
        for (String resource : List.of("/persistentvolumeclaims", "/pods")) {
            refused = request -> request.getTarget().contains(resource);

            assertThatThrownBy(() -> provider.inspect(plot).join()).as(resource).hasMessageContaining("refused");
        }
    }

    @Test
    void inspectExecErrorThrows() {
        PodPlot plot = planted(provider());
        CommandRunner broken = new CommandRunner() {
            @Override
            public String execute(String command) throws IOException {
                throw new IOException("exec broke");
            }

            @Override
            public String execute(String command, long timeoutSeconds) throws IOException {
                return execute(command);
            }

            @Override
            public void executeStreaming(String command, Consumer<String> lineConsumer, long timeoutSeconds) {
            }

            @Override
            public Optional<String> readFile(String remotePath) {
                return Optional.empty();
            }
        };
        KubernetesGroveProvider provider = withRunners(
            new KubernetesConfig(NS, IMAGE, null, null), pod -> broken,
            Duration.ofMinutes(5));

        assertThatThrownBy(() -> provider.inspect(plot).join()).hasMessageContaining("exec broke");
    }

    @Test
    void dormantKeepsPvc() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);

        assertThat(provider.dormant(plot).join().state()).isEqualTo(PlotState.DORMANT);
        assertThat(pod(plot)).isNull();
        assertThat(pvc(plot)).isNotNull();
    }

    @Test
    void dormantFailsIfPodRemains() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        holdPod(plot);

        assertThatThrownBy(() -> provider.dormant(plot).join()).hasMessageContaining("still exists");
    }

    private void holdPod(PodPlot plot) {
        server.hold("pods", plot.podName());
    }

    @Test
    void waterReplacesLeftoverPod() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        String leftover = pod(plot).getMetadata().getUid();

        PodPlot watered = (PodPlot) provider.water(plot.withState(PlotState.DORMANT)).join();

        assertThat(watered.state()).isEqualTo(PlotState.ROOTED);
        assertThat(pod(plot).getMetadata().getUid()).isNotEqualTo(leftover);
        assertThat(pod(plot).getSpec().getContainers().getFirst().getImage()).isEqualTo(IMAGE);
    }

    @Test
    void waterFailsWithoutCreatingAPodWhenTheVolumeIsGone() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = draft(provider, groveId);

        assertThatThrownBy(() -> provider.water(plot).join()).hasMessageContaining("volume");
        assertThat(pod(plot)).isNull();
    }

    @Test
    void uprootDeletesBoth() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);

        provider.uproot(plot).join();

        assertThat(pod(plot)).isNull();
        assertThat(pvc(plot)).isNull();
    }

    @Test
    void uprootSucceedsWhenNothingExists() {
        KubernetesGroveProvider provider = provider();

        provider.uproot(draft(provider, groveId)).join();
    }

    @Test
    void uprootFailsIfPvcRemains() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        server.hold("persistentvolumeclaims", plot.podName());

        assertThatThrownBy(() -> provider.uproot(plot).join())
            .hasMessageContaining("PersistentVolumeClaim")
            .hasMessageContaining("still exists");
    }

    @Test
    void forbiddenExecNamesNamespaceAndChartValue() {
        KubernetesGroveProvider provider = withRunners(
            new KubernetesConfig(NS, IMAGE, null, null), pod -> new PodCommandRunner(new PodExec(client, pod)),
            Duration.ofSeconds(1));
        refused = request -> request.getTarget().contains("/exec?");

        assertThatThrownBy(() -> provider.launch(draft(provider, groveId)))
            .hasMessageContaining("groves.enabled=true and groves.namespace=" + NS)
            .hasMessageContaining("pods/exec");
    }

    @Test
    void forbiddenNamesNamespaceAndChartValue() {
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
                .hasMessageContaining("namespace '" + NS + "'")
                .hasMessageContaining("groves.enabled")
                .hasMessageContaining("groves.namespace");
        }
    }

    @Test
    void availableWhenPodsCanBeListed() {
        assertThat(provider().isAvailable()).isTrue();
        refused = request -> true;
        assertThat(provider().isAvailable()).isFalse();
    }

    @Test
    void hostIsAPodRunnerAndOtherPlotsAreRefused() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = draft(provider, groveId);

        assertThat(provider.host(plot)).isSameAs(runner);
        assertThat(provider.workspacePath(plot)).isEqualTo(plot.workspacePath().toString());
        assertThat(provider.execTarget(plot).runtime()).isEqualTo(ContainerRuntime.DOCKER);
    }

    @Test
    void containerAccessNamesThePod() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = draft(provider, groveId);

        assertThat(provider.containerAccess(plot))
            .isEqualTo(new ContainerAccess.Pod(new PodRef(NS, plot.podName())));
    }

    @Test
    void aDormantPlotMayStillHoldAPod() {
        assertThat(provider().dormantMayHoldCompute()).isTrue();
    }
    /** What was sent before the change of client, but for quantities, which the server canonicalises. */
    @Test
    void thePodAndVolumeSentAreUnchanged() {
        PodPlot plot = planted(provider("fast"));
        String labels = """
            {"orchard.dev/provider-id":"%s","orchard.dev/plot-id":"%s","orchard.dev/grove-id":"%s"}"""
            .formatted(providerId, plot.id(), groveId);

        assertThat(server.created("pods")).isEqualTo(JsonParser.parseString("""
            {"apiVersion":"v1","kind":"Pod","metadata":{"labels":%1$s,"name":"%2$s"},
             "spec":{"automountServiceAccountToken":false,"containers":[{"image":"%3$s","name":"grove",
             "readinessProbe":{"exec":{"command":["docker","info"]},"periodSeconds":5,"timeoutSeconds":10},
             "resources":{"limits":{"cpu":"2","memory":"4Gi"},"requests":{"cpu":"2","memory":"4Gi"}},
             "securityContext":{"privileged":true},
             "volumeMounts":[{"mountPath":"/var/lib/orchard/workspaces","name":"grove","subPath":"workspaces"},
             {"mountPath":"/var/lib/docker","name":"grove","subPath":"docker"}]}],"restartPolicy":"Never",
             "volumes":[{"name":"grove","persistentVolumeClaim":{"claimName":"%2$s"}}]}}"""
            .formatted(labels, plot.podName(), IMAGE)));
        assertThat(server.created("persistentvolumeclaims")).isEqualTo(JsonParser.parseString("""
            {"apiVersion":"v1","kind":"PersistentVolumeClaim","metadata":{"labels":%s,"name":"%s"},
             "spec":{"accessModes":["ReadWriteOnce"],"resources":{"requests":{"storage":"50Gi"}},
             "storageClassName":"fast"}}""".formatted(labels, plot.podName())));
    }

    @Test
    void eventsAreSelectedByTheServer() {
        kubeletStatus = unschedulable();
        KubernetesGroveProvider provider = provider();
        PodPlot plot = draft(provider, groveId);

        assertThatThrownBy(() -> provider.launch(plot)).hasMessageContaining("not ready");

        assertThat(requests).anySatisfy(request -> assertThat(URLDecoder.decode(request, StandardCharsets.UTF_8))
            .contains("/events?fieldSelector=involvedObject.kind=PersistentVolumeClaim,involvedObject.name="
                + plot.podName()));
    }

}
