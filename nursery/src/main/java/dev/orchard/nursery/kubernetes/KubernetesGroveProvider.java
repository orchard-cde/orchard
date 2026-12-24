package dev.orchard.nursery.kubernetes;

import com.google.gson.JsonParseException;
import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.Plot;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.core.model.ProviderType;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.nursery.AbstractGroveProvider;
import dev.orchard.nursery.ContainerAccess;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ContainerLabels;
import dev.orchard.vine.ContainerVine;
import dev.orchard.vine.PodCommandRunner;
import dev.orchard.vine.PodExec;
import dev.orchard.vine.PodRef;
import dev.orchard.vine.ShellQuote;
import dev.orchard.vine.Vine;
import dev.orchard.vine.KubernetesClients;
import dev.orchard.vine.KubernetesRetry;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.JSON;
import io.kubernetes.client.openapi.apis.CoreV1Api;
import io.kubernetes.client.openapi.models.V1ContainerStateTerminated;
import io.kubernetes.client.openapi.models.V1ContainerStateWaiting;
import io.kubernetes.client.openapi.models.V1ContainerStatus;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaim;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1PodCondition;
import io.kubernetes.client.openapi.models.V1Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Grove provider whose substrate is a privileged pod running its own dockerd, with a volume that
 * outlives it. A pod is a {@link PodPlot}; commands reach it over the Kubernetes exec API.
 */
public class KubernetesGroveProvider extends AbstractGroveProvider<PodPlot, PodRef> {

    private static final Logger log = LoggerFactory.getLogger(KubernetesGroveProvider.class);

    private static final long PROBE_TIMEOUT_SECONDS = 30;
    private static final Duration CLOSE_DRAIN_LIMIT = Duration.ofMinutes(10);

    private final KubernetesConfig config;
    private final ApiClient client;
    private final CoreV1Api api;
    private final Function<PodRef, CommandRunner> runners;
    /** How long to wait for a pod to become Ready and for a deletion to show, and how often to look. */
    private final Duration readyTimeout;
    private final Duration deleteTimeout;
    private final Duration pollInterval;

    /** The provider owns {@code client} and closes it. */
    public KubernetesGroveProvider(UUID id, String name, KubernetesConfig config, FruitGrower fruitGrower,
                                   ApiClient client) {
        this(id, name, config, fruitGrower, client,
            pod -> new PodCommandRunner(new PodExec(client, pod)),
            Duration.ofMinutes(5), Duration.ofSeconds(120), Duration.ofSeconds(1));
    }

    private KubernetesGroveProvider(UUID id, String name, KubernetesConfig config, FruitGrower fruitGrower,
                                    ApiClient client, Function<PodRef, CommandRunner> runners,
                                    Duration readyTimeout, Duration deleteTimeout, Duration pollInterval) {
        super(id, name, PodPlot.class, Executors.newVirtualThreadPerTaskExecutor(), fruitGrower);
        this.config = config;
        this.client = client;
        this.api = new CoreV1Api(client);
        this.runners = runners;
        this.readyTimeout = readyTimeout;
        this.deleteTimeout = deleteTimeout;
        this.pollInterval = pollInterval;
    }

    @Override
    public ProviderType type() {
        return ProviderType.KUBERNETES;
    }

    @Override
    public boolean isAvailable() {
        try {
            KubernetesRetry.send(() -> api.listNamespacedPod(config.namespace()).limit(1).execute(), true);
            return true;
        } catch (ApiException | RuntimeException e) {
            log.debug("Cannot list pods in namespace {}", config.namespace(), e);
            return false;
        }
    }

    @Override
    protected PodPlot draft(UUID groveId, SeedlingSpec spec) {
        UUID id = UUID.randomUUID();
        return new PodPlot(id, groveId, id(), null, PlotState.GERMINATING, Instant.now(), null,
            Path.of(GrovePodSpec.WORKSPACE_ROOT, id.toString()), ContainerRuntime.DOCKER,
            new ContainerSpec(spec.cpuCores(), spec.memoryMb()), null,
            config.namespace(), "grove-" + id, spec.diskGb());
    }

    @Override
    protected PodRef launch(PodPlot plot) throws Exception {
        return explainingRefusals(plot.namespace(), () -> {
            KubernetesRetry.send(() -> api.createNamespacedPersistentVolumeClaim(plot.namespace(),
                GrovePodSpec.claim(plot, config.storageClass())).execute(), false);
            startPod(plot);
            hostFor(plot).execute("mkdir -p " + ShellQuote.quote(workspacePathFor(plot)));
            return refOf(plot);
        });
    }

    @Override
    protected PodPlot ready(PodPlot plot, PodRef pod) {
        return new PodPlot(plot.id(), plot.groveId(), plot.providerId(), pod.name(), plot.state(),
            plot.plantedAt(), plot.readyAt(), plot.workspacePath(), plot.runtime(), plot.spec(), plot.remoteUser(),
            plot.namespace(), plot.podName(), plot.diskGb());
    }

    @Override
    protected Vine vineFor(PodPlot plot) {
        return new ContainerVine(plot, hostFor(plot));
    }

    @Override
    protected CommandRunner hostFor(PodPlot plot) {
        return runners.apply(refOf(plot));
    }

    @Override
    protected ContainerRuntime runtime(PodPlot plot) {
        return plot.runtime();
    }

    @Override
    protected String workspacePathFor(PodPlot plot) {
        return plot.workspacePath().toString();
    }

    /** Replaces whatever pod is left with a new one on the same volume. */
    @Override
    public CompletableFuture<Plot> water(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(pod, () -> {
            deletePod(pod);
            if (claim(pod) == null) {
                throw new IllegalStateException("the volume of plot " + pod.id() + " is gone: no "
                    + "PersistentVolumeClaim " + pod.namespace() + "/" + pod.podName());
            }
            startPod(pod);
            return pod.withState(PlotState.ROOTED);
        });
    }

    @Override
    public CompletableFuture<Plot> dormant(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(pod, () -> {
            deletePod(pod);
            return pod.withState(PlotState.DORMANT);
        });
    }

    /** DORMANT covers a ready pod with no running fruit, and a pod not yet deleted. */
    @Override
    public boolean dormantMayHoldCompute() {
        return true;
    }

    @Override
    public ContainerAccess containerAccess(Plot plot) {
        PodPlot pod = narrow(plot);
        return new ContainerAccess.Pod(new PodRef(pod.namespace(), pod.podName()));
    }

    @Override
    public CompletableFuture<Plot> inspect(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(pod, () -> {
            if (claim(pod) == null) {
                return pod.withState(PlotState.WITHERED);
            }
            V1Pod found = pod(pod);
            boolean rooted = found != null && isReady(found)
                && !ContainerLabels.containerIds(hostFor(pod), pod.runtime().cli(), pod.id(), false,
                    PROBE_TIMEOUT_SECONDS).isEmpty();
            return pod.withState(rooted ? PlotState.ROOTED : PlotState.DORMANT);
        });
    }

    @Override
    public CompletableFuture<Void> uproot(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(pod, () -> {
            log.info("Uprooting plot {}", pod.id());
            deletePod(pod);
            delete(() -> api.deleteNamespacedPersistentVolumeClaim(pod.podName(), pod.namespace()).execute(),
                () -> claim(pod), "PersistentVolumeClaim " + pod.namespace() + "/" + pod.podName());
            return null;
        });
    }

    @Override
    public void close() {
        closeAfterDrain(() -> KubernetesClients.close(client), CLOSE_DRAIN_LIMIT);
    }

    private <T> CompletableFuture<T> async(PodPlot plot, Callable<T> task) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return explainingRefusals(plot.namespace(), task);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CompletionException(e);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, executor);
    }

    /** Rethrows a 403, however deeply wrapped, naming what grants the missing permission. */
    private static <T> T explainingRefusals(String namespace, Callable<T> task) throws Exception {
        try {
            return task.call();
        } catch (Exception e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof ApiException refusal && refusal.getCode() == 403) {
                    throw new IllegalStateException("Kubernetes refused access to namespace '" + namespace
                        + "': install the chart with groves.enabled=true and groves.namespace=" + namespace
                        + " (" + describe(refusal) + ")", e);
                }
            }
            throw e;
        }
    }

    private static PodRef refOf(PodPlot plot) {
        return new PodRef(plot.namespace(), plot.podName());
    }

    /** The server's own message when it sent one; the exception's runs to every response header. */
    private static String describe(ApiException refusal) {
        try {
            V1Status status = JSON.getGson().fromJson(refusal.getResponseBody(), V1Status.class);
            if (status != null && status.getMessage() != null) {
                return "HTTP " + refusal.getCode() + ": " + status.getMessage();
            }
        } catch (JsonParseException e) {
            // not a Status: the whole of the exception's message is all there is
        }
        return refusal.getMessage();
    }

    /** A call to the API server. */
    private interface Call<T> {
        T execute() throws ApiException;
    }

    /** What the repeatable {@code call} finds, or null when the server has no such object. */
    private static <T> T orNull(Call<T> call) throws ApiException {
        try {
            return KubernetesRetry.send(call::execute, true);
        } catch (ApiException e) {
            if (e.getCode() == 404) {
                return null;
            }
            throw e;
        }
    }

    private V1Pod pod(PodPlot plot) throws ApiException {
        return orNull(() -> api.readNamespacedPod(plot.podName(), plot.namespace()).execute());
    }

    private V1PersistentVolumeClaim claim(PodPlot plot) throws ApiException {
        return orNull(() -> api.readNamespacedPersistentVolumeClaim(plot.podName(), plot.namespace()).execute());
    }

    private static boolean isReady(V1Pod pod) {
        return pod.getMetadata().getDeletionTimestamp() == null
            && pod.getStatus() != null
            && "Running".equals(pod.getStatus().getPhase())
            && orEmpty(pod.getStatus().getConditions()).stream()
                .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
    }

    /** The client leaves an absent list null. */
    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }

    /** Creates the pod and waits until it is Ready, which its readiness probe ties to dockerd answering. */
    private void startPod(PodPlot plot) throws ApiException, InterruptedException {
        KubernetesRetry.send(() -> api.createNamespacedPod(plot.namespace(), GrovePodSpec.pod(plot, config.hostImage())).execute(), false);
        long deadline = System.nanoTime() + readyTimeout.toNanos();
        while (true) {
            V1Pod pod = pod(plot);
            if (pod != null && isReady(pod)) {
                return;
            }
            String phase = pod == null || pod.getStatus() == null ? null : pod.getStatus().getPhase();
            boolean finished = pod == null || "Failed".equals(phase) || "Succeeded".equals(phase);
            if (finished || System.nanoTime() >= deadline) {
                throw new IllegalStateException(notReady(plot, pod, finished));
            }
            Thread.sleep(pollInterval);
        }
    }

    private String notReady(PodPlot plot, V1Pod pod, boolean finished) {
        StringBuilder message = new StringBuilder("Pod ").append(plot.namespace()).append('/').append(plot.podName())
            .append(finished ? " ended before becoming ready" : " was not ready after " + readyTimeout);
        podReasons(pod).forEach(reason -> message.append("; ").append(reason));
        try {
            claimEvents(plot).forEach(reason -> message.append("; ").append(reason));
            V1PersistentVolumeClaim claim = claim(plot);
            // The API server fills in the class when the cluster has a default one.
            if (config.storageClass() == null && claim != null && claim.getSpec().getStorageClassName() == null) {
                message.append("; the volume has no StorageClass and the cluster has no default StorageClass: ")
                    .append("set the provider's 'storageClass'");
            }
        } catch (ApiException e) {
            message.append("; the volume's events could not be read: ").append(describe(e));
        }
        return message.toString();
    }

    private static List<String> podReasons(V1Pod pod) {
        List<String> reasons = new ArrayList<>();
        if (pod == null) {
            reasons.add("the pod no longer exists");
            return reasons;
        }
        if (pod.getStatus() == null) {
            return reasons;
        }
        addReason(reasons, "pod " + pod.getStatus().getPhase(), pod.getStatus().getReason(),
            pod.getStatus().getMessage());
        for (V1PodCondition condition : orEmpty(pod.getStatus().getConditions())) {
            if (!"True".equals(condition.getStatus())) {
                addReason(reasons, condition.getType(), condition.getReason(), condition.getMessage());
            }
        }
        for (V1ContainerStatus container : orEmpty(pod.getStatus().getContainerStatuses())) {
            if (container.getState() == null) {
                continue;
            }
            V1ContainerStateWaiting waiting = container.getState().getWaiting();
            if (waiting != null) {
                addReason(reasons, "container waiting", waiting.getReason(), waiting.getMessage());
            }
            V1ContainerStateTerminated terminated = container.getState().getTerminated();
            if (terminated != null) {
                addReason(reasons, "container exited " + terminated.getExitCode(), terminated.getReason(),
                    terminated.getMessage());
            }
        }
        return reasons;
    }

    private static void addReason(List<String> reasons, String subject, String reason, String message) {
        if (reason == null && message == null) {
            return;
        }
        reasons.add(subject + ": " + String.join(" - ",
            Stream.of(reason, message).filter(Objects::nonNull).toList()));
    }

    private List<String> claimEvents(PodPlot plot) throws ApiException {
        var events = api.listNamespacedEvent(plot.namespace())
            .fieldSelector("involvedObject.kind=PersistentVolumeClaim,involvedObject.name=" + plot.podName());
        return KubernetesRetry.send(events::execute, true).getItems().stream()
            .map(e -> "volume " + e.getReason() + ": " + e.getMessage())
            .toList();
    }

    private void deletePod(PodPlot plot) throws ApiException, InterruptedException {
        delete(() -> api.deleteNamespacedPod(plot.podName(), plot.namespace()).execute(),
            () -> pod(plot), "Pod " + plot.namespace() + "/" + plot.podName());
    }

    /** Deletes and waits until the object is observed gone; deleting what does not exist succeeds. */
    private void delete(Call<?> delete, Call<?> read, String description)
            throws ApiException, InterruptedException {
        orNull(delete);
        long deadline = System.nanoTime() + deleteTimeout.toNanos();
        while (read.execute() != null) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException(
                    description + " still exists " + deleteTimeout + " after it was deleted");
            }
            Thread.sleep(pollInterval);
        }
    }
}
