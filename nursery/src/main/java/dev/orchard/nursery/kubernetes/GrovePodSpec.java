package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.PodPlot;
import io.kubernetes.client.custom.Quantity;
import io.kubernetes.client.openapi.models.V1Container;
import io.kubernetes.client.openapi.models.V1ExecAction;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaim;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaimSpec;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaimVolumeSource;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1PodSpec;
import io.kubernetes.client.openapi.models.V1Probe;
import io.kubernetes.client.openapi.models.V1ResourceRequirements;
import io.kubernetes.client.openapi.models.V1SecurityContext;
import io.kubernetes.client.openapi.models.V1Volume;
import io.kubernetes.client.openapi.models.V1VolumeMount;
import io.kubernetes.client.openapi.models.V1VolumeResourceRequirements;

import java.util.List;
import java.util.Map;

/** The Kubernetes objects behind one {@link PodPlot}. */
final class GrovePodSpec {

    static final String WORKSPACE_ROOT = "/var/lib/orchard/workspaces";

    private static final String VOLUME = "grove";

    private GrovePodSpec() {
    }

    static V1PersistentVolumeClaim claim(PodPlot plot, String storageClass) {
        return new V1PersistentVolumeClaim()
            .apiVersion("v1")
            .kind("PersistentVolumeClaim")
            .metadata(metadata(plot))
            .spec(new V1PersistentVolumeClaimSpec()
                .accessModes(List.of("ReadWriteOnce"))
                .storageClassName(storageClass)
                .resources(new V1VolumeResourceRequirements()
                    .requests(Map.of("storage", new Quantity(plot.diskGb() + "Gi")))));
    }

    /** No command or args: the image's own start command prepares the volume and runs dockerd. */
    static V1Pod pod(PodPlot plot, String hostImage) {
        Map<String, Quantity> resources = Map.of(
            "cpu", new Quantity(Integer.toString(plot.spec().cpuCores())),
            "memory", new Quantity(plot.spec().memoryMb() + "Mi"));
        V1Container grove = new V1Container()
            .name("grove")
            .image(hostImage)
            .securityContext(new V1SecurityContext().privileged(true))
            .resources(new V1ResourceRequirements().requests(resources).limits(resources))
            .readinessProbe(new V1Probe()
                .exec(new V1ExecAction().command(List.of("docker", "info")))
                .periodSeconds(5)
                .timeoutSeconds(10))
            .volumeMounts(List.of(
                new V1VolumeMount().name(VOLUME).subPath("workspaces").mountPath(WORKSPACE_ROOT),
                new V1VolumeMount().name(VOLUME).subPath("docker").mountPath("/var/lib/docker")));
        return new V1Pod()
            .apiVersion("v1")
            .kind("Pod")
            .metadata(metadata(plot))
            .spec(new V1PodSpec()
                .restartPolicy("Never")
                .automountServiceAccountToken(false)
                .containers(List.of(grove))
                .volumes(List.of(new V1Volume()
                    .name(VOLUME)
                    .persistentVolumeClaim(new V1PersistentVolumeClaimVolumeSource().claimName(plot.podName())))));
    }

    private static V1ObjectMeta metadata(PodPlot plot) {
        return new V1ObjectMeta()
            .name(plot.podName())
            .labels(Map.of(
                "orchard.dev/grove-id", plot.groveId().toString(),
                "orchard.dev/plot-id", plot.id().toString(),
                "orchard.dev/provider-id", plot.providerId().toString()));
    }
}
