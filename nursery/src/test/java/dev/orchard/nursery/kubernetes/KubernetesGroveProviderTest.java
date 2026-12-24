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
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.EventList;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.PodStatusBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.mockwebserver.MockWebServer;
import io.fabric8.mockwebserver.http.Dispatcher;
import io.fabric8.mockwebserver.http.MockResponse;
import io.fabric8.mockwebserver.http.RecordedRequest;
import io.fabric8.mockwebserver.http.WebSocket;
import io.fabric8.mockwebserver.http.WebSocketListener;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
    private volatile PodStatus kubeletStatus = ready();
    private volatile String runningContainers = "abc123\n";
    private volatile Predicate<RecordedRequest> refused = request -> false;
    private volatile int refusalCode = 403;

    private MockWebServer server;
    private KubernetesClient client;
    private Thread kubelet;

    @BeforeEach
    void start() {
        server = new MockWebServer();
        KubernetesCrudDispatcher crud = new KubernetesCrudDispatcher();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                requests.add(request.method() + " " + request.getPath());
                if (refused.test(request)) {
                    return new MockResponse().setResponseCode(refusalCode)
                        .setHeader("Content-Type", "application/json")
                        .setBody("{\"kind\":\"Status\",\"code\":" + refusalCode + ",\"message\":\"refused\"}");
                }
                if (request.getPath().contains("/events?fieldSelector=")) {
                    return selectedEvents(crud, request.getPath());
                }
                return crud.dispatch(request);
            }

            @Override
            public void shutdown() {
                crud.shutdown();
            }
        });
        server.start();
        Config config = new ConfigBuilder(Config.empty())
            .withMasterUrl("http://" + server.getHostName() + ":" + server.getPort())
            .withRequestRetryBackoffLimit(0)
            .build();
        client = new KubernetesClientBuilder().withConfig(config).build();
        kubelet = Thread.ofVirtual().start(this::runKubelet);
    }

    @AfterEach
    void stop() throws InterruptedException {
        kubelet.interrupt();
        kubelet.join();
        client.close();
        server.shutdown();
    }

    /** The CRUD mock cannot select events by their involved object, so the selector is applied here. */
    private static MockResponse selectedEvents(KubernetesCrudDispatcher crud, String path) {
        URI uri = URI.create(path);
        Map<String, String> selector = Stream.of(uri.getQuery().substring("fieldSelector=".length()).split(","))
            .map(term -> term.split("=", 2))
            .collect(Collectors.toMap(term -> term[0], term -> term[1]));
        KubernetesSerialization json = new KubernetesSerialization();
        EventList events = json.unmarshal(crud.handleGet(uri.getPath()).getBody().readUtf8(), EventList.class);
        events.getItems().removeIf(event ->
            !event.getInvolvedObject().getKind().equals(selector.get("involvedObject.kind"))
                || !event.getInvolvedObject().getName().equals(selector.get("involvedObject.name")));
        return new MockResponse().setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(json.asJson(events));
    }

    private void runKubelet() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                PodStatus status = kubeletStatus;
                if (status != null) {
                    for (Pod pod : client.pods().inNamespace(NS).list().getItems()) {
                        if (pod.getStatus() == null || pod.getStatus().getPhase() == null) {
                            pod.setStatus(status);
                            client.pods().inNamespace(NS).resource(pod).updateStatus();
                        }
                    }
                }
                Thread.sleep(5);
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                // the pod went away between list and update, or the API is refusing
            }
        }
    }

    private static PodStatus ready() {
        return new PodStatusBuilder().withPhase("Running")
            .addNewCondition().withType("Ready").withStatus("True").endCondition()
            .build();
    }

    private static PodStatus unschedulable() {
        return new PodStatusBuilder().withPhase("Pending")
            .addNewCondition().withType("PodScheduled").withStatus("False").withReason("Unschedulable")
            .withMessage("0/3 nodes are available: insufficient memory").endCondition()
            .addNewContainerStatus().withName("grove").withNewState().withNewWaiting()
            .withReason("ImagePullBackOff").withMessage("no such image").endWaiting().endState()
            .endContainerStatus()
            .build();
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
        return new KubernetesGroveProvider(providerId, "k8s",
            new KubernetesConfig(NS, IMAGE, storageClass, null), new FruitGrower(), client, pod -> runner,
            new KubernetesGroveProvider.Timings(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofMillis(10)));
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

    private Pod pod(PodPlot plot) {
        return client.pods().inNamespace(NS).withName(plot.podName()).get();
    }

    private PersistentVolumeClaim pvc(PodPlot plot) {
        return client.persistentVolumeClaims().inNamespace(NS).withName(plot.podName()).get();
    }

    private void deletePod(PodPlot plot) {
        client.pods().inNamespace(NS).withName(plot.podName()).delete();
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
        PersistentVolumeClaim claim = pvc(plot);
        assertThat(claim.getMetadata().getLabels()).containsAllEntriesOf(labels);
        assertThat(claim.getSpec().getAccessModes()).containsExactly("ReadWriteOnce");
        assertThat(claim.getSpec().getResources().getRequests()).containsExactly(
            Map.entry("storage", new Quantity("50Gi")));
        assertThat(claim.getSpec().getStorageClassName()).isNull();

        Pod pod = pod(plot);
        assertThat(pod.getMetadata().getName()).isEqualTo("grove-" + plot.id());
        assertThat(pod.getMetadata().getLabels()).containsAllEntriesOf(labels);
        assertThat(pod.getSpec().getRestartPolicy()).isEqualTo("Never");
        assertThat(pod.getSpec().getAutomountServiceAccountToken()).isFalse();
        assertThat(pod.getSpec().getContainers()).hasSize(1);
        var container = pod.getSpec().getContainers().getFirst();
        assertThat(container.getImage()).isEqualTo(IMAGE);
        assertThat(container.getCommand()).isEmpty();
        assertThat(container.getArgs()).isEmpty();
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
        client.v1().events().inNamespace(NS).resource(new EventBuilder()
            .withNewMetadata().withName("e1").withNamespace(NS).endMetadata()
            .withNewInvolvedObject().withKind("PersistentVolumeClaim").withName(plot.podName()).withNamespace(NS)
            .endInvolvedObject()
            .withReason("ProvisioningFailed").withMessage("volume plugin exploded")
            .build()).create();
        client.v1().events().inNamespace(NS).resource(new EventBuilder()
            .withNewMetadata().withName("e2").withNamespace(NS).endMetadata()
            .withNewInvolvedObject().withKind("PersistentVolumeClaim").withName("another-claim").withNamespace(NS)
            .endInvolvedObject()
            .withReason("ProvisioningFailed").withMessage("another grove's trouble")
            .build()).create();
        client.v1().events().inNamespace(NS).resource(new EventBuilder()
            .withNewMetadata().withName("e3").withNamespace(NS).endMetadata()
            .withNewInvolvedObject().withKind("Pod").withName(plot.podName()).withNamespace(NS)
            .endInvolvedObject()
            .withReason("Scheduled").withMessage("not a volume event")
            .build()).create();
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
        kubeletStatus = new PodStatusBuilder().withPhase("Failed").withReason("Evicted").build();
        KubernetesGroveProvider provider = new KubernetesGroveProvider(providerId, "k8s",
            new KubernetesConfig(NS, IMAGE, null, null), new FruitGrower(), client, pod -> runner,
            new KubernetesGroveProvider.Timings(Duration.ofMinutes(5), Duration.ofSeconds(1), Duration.ofMillis(10)));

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
        kubeletStatus = unschedulable();
        client.pods().inNamespace(NS).resource(new PodBuilder()
            .withNewMetadata().withName(plot.podName()).endMetadata().build()).create();

        assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void inspectFailedPodWithPvcIsDormant() {
        KubernetesGroveProvider provider = provider();
        PodPlot plot = planted(provider);
        Pod failed = pod(plot);
        failed.setStatus(new PodStatusBuilder(ready()).withPhase("Failed").build());
        client.pods().inNamespace(NS).resource(failed).updateStatus();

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
            refused = request -> request.getPath().contains(resource);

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
        KubernetesGroveProvider provider = new KubernetesGroveProvider(providerId, "k8s",
            new KubernetesConfig(NS, IMAGE, null, null), new FruitGrower(), client, pod -> broken,
            KubernetesGroveProvider.Timings.DEFAULT);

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
        client.pods().inNamespace(NS).withName(plot.podName()).edit(p -> new PodBuilder(p)
            .editMetadata().addToFinalizers("test/hold").endMetadata().build());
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
        client.persistentVolumeClaims().inNamespace(NS).withName(plot.podName()).edit(c -> {
            c.getMetadata().setFinalizers(List.of("kubernetes.io/pvc-protection"));
            return c;
        });

        assertThatThrownBy(() -> provider.uproot(plot).join())
            .hasMessageContaining("PersistentVolumeClaim")
            .hasMessageContaining("still exists");
    }

    @Test
    void forbiddenExecNamesNamespaceAndChartValue() {
        KubernetesGroveProvider provider = new KubernetesGroveProvider(providerId, "k8s",
            new KubernetesConfig(NS, IMAGE, null, null), new FruitGrower(), client,
            pod -> new PodCommandRunner(new PodExec(client, pod)),
            new KubernetesGroveProvider.Timings(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofMillis(10)));
        refused = request -> request.getPath().contains("/exec?");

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
            .isEqualTo(new ContainerAccess(null, NS, plot.podName()));
    }

    @Test
    void aDormantPlotMayStillHoldAPod() {
        assertThat(provider().dormantMayHoldCompute()).isTrue();
    }
}
