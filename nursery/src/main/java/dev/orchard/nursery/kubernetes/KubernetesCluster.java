package dev.orchard.nursery.kubernetes;

import com.google.gson.JsonParseException;
import dev.orchard.core.model.PodPlot;
import dev.orchard.vine.KubernetesClients;
import dev.orchard.vine.PodCommandRunner;
import dev.orchard.vine.PodExec;
import dev.orchard.vine.PodRef;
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

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

/**
 * The cluster as the Kubernetes provider uses it: its pods and volume claims, exec into them, and what
 * went wrong when one of those fails.
 */
class KubernetesCluster implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(KubernetesCluster.class);

    /** How often the claim is read and replaced before a conflict is given up on. */
    private static final int RECORD_ATTEMPTS = 5;

    private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);

    private final KubernetesConfig config;
    private final ApiClient client;
    private final CoreV1Api api;

    /** The cluster owns {@code client} and closes it. */
    KubernetesCluster(KubernetesConfig config, ApiClient client) {
        this.config = config;
        this.client = client;
        this.api = new CoreV1Api(client);
    }

    @Override
    public void close() {
        KubernetesClients.close(client);
    }

    boolean canListPods(String namespace) {
        try {
            config.retry().send(() -> api.listNamespacedPod(namespace).limit(1).execute(), true);
            return true;
        } catch (ApiException | RuntimeException e) {
            log.debug("Cannot list pods in namespace {}", namespace, e);
            return false;
        }
    }

    PodCommandRunner runner(PodRef pod) {
        return new PodCommandRunner(exec(pod));
    }

    PodExec exec(PodRef pod) {
        return new PodExec(client, pod, config.retry());
    }

    /** What the server has of this pod, or null. */
    V1Pod read(PodRef pod) throws ApiException {
        return orNull(() -> api.readNamespacedPod(pod.name(), pod.namespace()).execute());
    }

    /** The plot's volume claim, or null. */
    V1PersistentVolumeClaim claim(PodPlot plot) throws ApiException {
        return orNull(() -> api.readNamespacedPersistentVolumeClaim(plot.podName(), plot.namespace()).execute());
    }

    void createClaim(PodPlot plot, V1PersistentVolumeClaim claim) throws ApiException {
        config.retry().send(() -> api.createNamespacedPersistentVolumeClaim(plot.namespace(), claim).execute(),
            false);
    }

    void annotateClaim(PodPlot plot, String annotation, String value) throws ApiException {
        for (int attempt = 1; ; attempt++) {
            V1PersistentVolumeClaim claim = claim(plot);
            claim.getMetadata().putAnnotationsItem(annotation, value);
            try {
                config.retry().send(() -> api.replaceNamespacedPersistentVolumeClaim(plot.podName(),
                    plot.namespace(), claim).execute(), false);
                return;
            } catch (ApiException e) {
                // The volume's controllers write to the claim too.
                if (e.getCode() != 409 || attempt == RECORD_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    void deleteClaim(PodPlot plot) throws ApiException, InterruptedException {
        delete(() -> api.deleteNamespacedPersistentVolumeClaim(plot.podName(), plot.namespace()).execute(),
            () -> claim(plot), "PersistentVolumeClaim " + plot.namespace() + "/" + plot.podName());
    }

    /** Whether {@code policy} refuses {@code manifest}, asked without creating it. */
    boolean rejects(V1Pod manifest, String policy) throws ApiException {
        try {
            config.retry().send(() -> api.createNamespacedPod(manifest.getMetadata().getNamespace(), manifest)
                .dryRun("All").execute(), true);
            return false;
        } catch (ApiException e) {
            // What a ValidatingAdmissionPolicy answers, naming itself; a 403 is the server refusing the asking.
            if (e.getCode() == 422) {
                return describe(e).contains(policy);
            }
            throw e;
        }
    }

    /** Creates one of the plot's pods and waits until it is Ready. */
    void startPod(PodPlot plot, V1Pod manifest) throws ApiException, InterruptedException {
        PodRef ref = new PodRef(manifest.getMetadata().getNamespace(), manifest.getMetadata().getName());
        config.retry().send(() -> api.createNamespacedPod(ref.namespace(), manifest).execute(), false);
        Duration timeout = Duration.ofSeconds(config.readyTimeoutSeconds());
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            V1Pod pod = read(ref);
            if (pod != null && isReady(pod)) {
                return;
            }
            String phase = pod == null || pod.getStatus() == null ? null : pod.getStatus().getPhase();
            boolean finished = pod == null || "Failed".equals(phase) || "Succeeded".equals(phase);
            if (finished || System.nanoTime() >= deadline) {
                boolean mountsVolume = orEmpty(manifest.getSpec().getVolumes()).stream()
                    .anyMatch(volume -> volume.getPersistentVolumeClaim() != null);
                throw new IllegalStateException(notReady(plot, ref, mountsVolume, pod, finished));
            }
            Thread.sleep(POLL_INTERVAL);
        }
    }

    /**
     * Runs a pod to its end, reports whether it succeeded, and deletes it either way. A pod that has not
     * finished by the deadline, such as one whose image never pulled, is an error, not an answer.
     */
    boolean runToCompletion(V1Pod manifest) throws ApiException, InterruptedException {
        PodRef ref = new PodRef(manifest.getMetadata().getNamespace(), manifest.getMetadata().getName());
        config.retry().send(() -> api.createNamespacedPod(ref.namespace(), manifest).execute(), false);
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(config.readyTimeoutSeconds()).toNanos();
            while (true) {
                V1Pod pod = read(ref);
                if (pod == null) {
                    throw new IllegalStateException("Pod " + ref.namespace() + "/" + ref.name() + " was removed "
                        + "before it finished");
                }
                String phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
                if ("Succeeded".equals(phase)) {
                    return true;
                }
                if ("Failed".equals(phase)) {
                    return false;
                }
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException("Pod " + ref.namespace() + "/" + ref.name() + " did not finish "
                        + "within " + config.readyTimeoutSeconds() + " s; it is " + (phase == null ? "not started" : phase));
                }
                Thread.sleep(POLL_INTERVAL);
            }
        } finally {
            deleteQuietly(ref);
        }
    }

    /** Whether the ConfigMap exists in the namespace. */
    boolean hasConfigMap(String namespace, String name) throws ApiException {
        return orNull(() -> api.readNamespacedConfigMap(name, namespace).execute()) != null;
    }

    static boolean isReady(V1Pod pod) {
        return pod.getMetadata().getDeletionTimestamp() == null
            && pod.getStatus() != null
            && "Running".equals(pod.getStatus().getPhase())
            && orEmpty(pod.getStatus().getConditions()).stream()
                .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
    }

    void deletePod(PodRef pod) throws ApiException, InterruptedException {
        delete(() -> api.deleteNamespacedPod(pod.name(), pod.namespace()).execute(),
            () -> read(pod), "Pod " + pod.namespace() + "/" + pod.name());
    }

    /** For the cleanup after a failed plant, which must not hide the failure. */
    void deleteQuietly(PodRef pod) {
        try {
            deletePod(pod);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Could not delete pod {}/{}", pod.namespace(), pod.name(), e);
        }
    }

    /** A pod evicted for its use of the node's disk or memory only drops its execs; the pod says why. */
    void logEviction(PodRef ref) {
        try {
            V1Pod pod = read(ref);
            if (pod != null && pod.getStatus() != null && "Evicted".equals(pod.getStatus().getReason())) {
                log.error("Pod {}/{} was evicted: {}", ref.namespace(), ref.name(), pod.getStatus().getMessage());
            }
        } catch (ApiException | RuntimeException e) {
            log.warn("Could not read pod {}/{}", ref.namespace(), ref.name(), e);
        }
    }

    /** Rethrows a 403, however deeply wrapped, naming what to change. */
    <T> T explainingRefusals(Callable<T> task) throws Exception {
        try {
            return task.call();
        } catch (Exception e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof ApiException refusal && refusal.getCode() == 403) {
                    if (describe(refusal).contains("violates PodSecurity")) {
                        throw new IllegalStateException("Namespace '" + config.namespace() + "' enforces a Pod "
                            + "Security level that refuses grove pods: label it "
                            + "pod-security.kubernetes.io/enforce=privileged (" + describe(refusal) + ")", e);
                    }
                    throw new IllegalStateException("Kubernetes refused access: this provider needs namespace '"
                        + config.namespace() + "' with RoleBindings to the chart's ClusterRoles; install the chart "
                        + "with groves.enabled=true, then add it to groves.namespaces (name: " + config.namespace()
                        + ") or bind the roles by hand (" + describe(refusal) + ")", e);
                }
            }
            throw e;
        }
    }

    /** The server's own message when it sent one; the exception's runs to every response header. */
    static String describe(ApiException refusal) {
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
    private <T> T orNull(Call<T> call) throws ApiException {
        try {
            return config.retry().send(call::execute, true);
        } catch (ApiException e) {
            if (e.getCode() == 404) {
                return null;
            }
            throw e;
        }
    }

    /** The client leaves an absent list null. */
    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }

    private String notReady(PodPlot plot, PodRef ref, boolean mountsVolume, V1Pod pod, boolean finished) {
        StringBuilder message = new StringBuilder("Pod ").append(ref.namespace()).append('/').append(ref.name())
            .append(finished ? " ended before becoming ready"
                : " was not ready after " + Duration.ofSeconds(config.readyTimeoutSeconds()));
        podReasons(pod).forEach(reason -> message.append("; ").append(reason));
        if (!mountsVolume) {
            return message.toString();
        }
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
        // BuildKit is an init container.
        for (V1ContainerStatus container : Stream.concat(
                orEmpty(pod.getStatus().getInitContainerStatuses()).stream(),
                orEmpty(pod.getStatus().getContainerStatuses()).stream()).toList()) {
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
        return config.retry().send(events::execute, true).getItems().stream()
            .map(e -> "volume " + e.getReason() + ": " + e.getMessage())
            .toList();
    }

    /** Deletes and waits until the object is observed gone; deleting what does not exist succeeds. */
    private void delete(Call<?> delete, Call<?> read, String description)
            throws ApiException, InterruptedException {
        orNull(delete);
        Duration timeout = Duration.ofSeconds(config.deleteTimeoutSeconds());
        long deadline = System.nanoTime() + timeout.toNanos();
        while (read.execute() != null) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException(description + " still exists " + timeout + " after it was deleted");
            }
            Thread.sleep(POLL_INTERVAL);
        }
    }
}
