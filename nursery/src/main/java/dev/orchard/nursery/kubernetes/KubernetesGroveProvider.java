package dev.orchard.nursery.kubernetes;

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
import io.fabric8.kubernetes.api.model.ContainerStateTerminated;
import io.fabric8.kubernetes.api.model.ContainerStateWaiting;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ListOptionsBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.Resource;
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

    /** How long to wait for a pod to become Ready and for a deletion to show, and how often to look. */
    record Timings(Duration ready, Duration delete, Duration poll) {
        static final Timings DEFAULT =
            new Timings(Duration.ofMinutes(5), Duration.ofSeconds(120), Duration.ofSeconds(1));
    }

    private final KubernetesConfig config;
    private final KubernetesClient client;
    private final Function<PodRef, CommandRunner> runners;
    private final Timings timings;

    /** The provider owns {@code client} and closes it. */
    public KubernetesGroveProvider(UUID id, String name, KubernetesConfig config, FruitGrower fruitGrower,
                                   KubernetesClient client) {
        this(id, name, config, fruitGrower, client,
            pod -> new PodCommandRunner(new PodExec(client, pod)), Timings.DEFAULT);
    }

    KubernetesGroveProvider(UUID id, String name, KubernetesConfig config, FruitGrower fruitGrower,
                            KubernetesClient client, Function<PodRef, CommandRunner> runners, Timings timings) {
        super(id, name, PodPlot.class, Executors.newVirtualThreadPerTaskExecutor(), fruitGrower);
        this.config = config;
        this.client = client;
        this.runners = runners;
        this.timings = timings;
    }

    @Override
    public ProviderType type() {
        return ProviderType.KUBERNETES;
    }

    @Override
    public boolean isAvailable() {
        try {
            client.pods().inNamespace(config.namespace()).list(new ListOptionsBuilder().withLimit(1L).build());
            return true;
        } catch (RuntimeException e) {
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
            client.persistentVolumeClaims().inNamespace(plot.namespace())
                .resource(GrovePodSpec.claim(plot, config.storageClass())).create();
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
            if (claim(pod).get() == null) {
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
        return new ContainerAccess(null, pod.namespace(), pod.podName());
    }

    @Override
    public CompletableFuture<Plot> inspect(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(pod, () -> {
            if (claim(pod).get() == null) {
                return pod.withState(PlotState.WITHERED);
            }
            Pod found = pod(pod).get();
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
            delete(claim(pod), "PersistentVolumeClaim " + pod.namespace() + "/" + pod.podName());
            return null;
        });
    }

    @Override
    public void close() {
        closeAfterDrain(client, CLOSE_DRAIN_LIMIT);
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
                if (cause instanceof KubernetesClientException refusal && refusal.getCode() == 403) {
                    throw new IllegalStateException("Kubernetes refused access to namespace '" + namespace
                        + "': install the chart with groves.enabled=true and groves.namespace=" + namespace
                        + " (" + refusal.getMessage() + ")", e);
                }
            }
            throw e;
        }
    }

    private static PodRef refOf(PodPlot plot) {
        return new PodRef(plot.namespace(), plot.podName());
    }

    private Resource<Pod> pod(PodPlot plot) {
        return client.pods().inNamespace(plot.namespace()).withName(plot.podName());
    }

    private Resource<PersistentVolumeClaim> claim(PodPlot plot) {
        return client.persistentVolumeClaims().inNamespace(plot.namespace()).withName(plot.podName());
    }

    private static boolean isReady(Pod pod) {
        return pod.getMetadata().getDeletionTimestamp() == null
            && pod.getStatus() != null
            && "Running".equals(pod.getStatus().getPhase())
            && pod.getStatus().getConditions().stream()
                .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
    }

    /** Creates the pod and waits until it is Ready, which its readiness probe ties to dockerd answering. */
    private void startPod(PodPlot plot) throws InterruptedException {
        client.pods().inNamespace(plot.namespace()).resource(GrovePodSpec.pod(plot, config.hostImage())).create();
        long deadline = System.nanoTime() + timings.ready().toNanos();
        while (true) {
            Pod pod = pod(plot).get();
            if (pod != null && isReady(pod)) {
                return;
            }
            String phase = pod == null || pod.getStatus() == null ? null : pod.getStatus().getPhase();
            boolean finished = pod == null || "Failed".equals(phase) || "Succeeded".equals(phase);
            if (finished || System.nanoTime() >= deadline) {
                throw new IllegalStateException(notReady(plot, pod, finished));
            }
            Thread.sleep(timings.poll());
        }
    }

    private String notReady(PodPlot plot, Pod pod, boolean finished) {
        StringBuilder message = new StringBuilder("Pod ").append(plot.namespace()).append('/').append(plot.podName())
            .append(finished ? " ended before becoming ready" : " was not ready after " + timings.ready());
        podReasons(pod).forEach(reason -> message.append("; ").append(reason));
        try {
            claimEvents(plot).forEach(reason -> message.append("; ").append(reason));
            PersistentVolumeClaim claim = claim(plot).get();
            // The API server fills in the class when the cluster has a default one.
            if (config.storageClass() == null && claim != null && claim.getSpec().getStorageClassName() == null) {
                message.append("; the volume has no StorageClass and the cluster has no default StorageClass: ")
                    .append("set the provider's 'storageClass'");
            }
        } catch (KubernetesClientException e) {
            message.append("; the volume's events could not be read: ").append(e.getMessage());
        }
        return message.toString();
    }

    private static List<String> podReasons(Pod pod) {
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
        for (PodCondition condition : pod.getStatus().getConditions()) {
            if (!"True".equals(condition.getStatus())) {
                addReason(reasons, condition.getType(), condition.getReason(), condition.getMessage());
            }
        }
        for (ContainerStatus container : pod.getStatus().getContainerStatuses()) {
            if (container.getState() == null) {
                continue;
            }
            ContainerStateWaiting waiting = container.getState().getWaiting();
            if (waiting != null) {
                addReason(reasons, "container waiting", waiting.getReason(), waiting.getMessage());
            }
            ContainerStateTerminated terminated = container.getState().getTerminated();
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

    private List<String> claimEvents(PodPlot plot) {
        List<Event> events = client.v1().events().inNamespace(plot.namespace()).list().getItems();
        return events.stream()
            .filter(e -> e.getInvolvedObject() != null
                && "PersistentVolumeClaim".equals(e.getInvolvedObject().getKind())
                && plot.podName().equals(e.getInvolvedObject().getName()))
            .map(e -> "volume " + e.getReason() + ": " + e.getMessage())
            .toList();
    }

    private void deletePod(PodPlot plot) throws InterruptedException {
        delete(pod(plot), "Pod " + plot.namespace() + "/" + plot.podName());
    }

    /** Deletes and waits until the object is observed gone; deleting what does not exist succeeds. */
    private <T extends HasMetadata> void delete(Resource<T> resource, String description)
            throws InterruptedException {
        resource.delete();
        long deadline = System.nanoTime() + timings.delete().toNanos();
        while (resource.get() != null) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException(
                    description + " still exists " + timings.delete() + " after it was deleted");
            }
            Thread.sleep(timings.poll());
        }
    }
}
