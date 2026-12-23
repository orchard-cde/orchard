package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.PodPlot;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;

import java.util.Map;

/** The Kubernetes objects behind one {@link PodPlot}. */
final class GrovePodSpec {

    static final String WORKSPACE_ROOT = "/var/lib/orchard/workspaces";

    private static final String VOLUME = "grove";

    private GrovePodSpec() {
    }

    static PersistentVolumeClaim claim(PodPlot plot, String storageClass) {
        return new PersistentVolumeClaimBuilder()
            .withNewMetadata()
                .withName(plot.podName())
                .withLabels(labels(plot))
            .endMetadata()
            .withNewSpec()
                .withAccessModes("ReadWriteOnce")
                .withStorageClassName(storageClass)
                .withNewResources()
                    .addToRequests("storage", new Quantity(plot.diskGb() + "Gi"))
                .endResources()
            .endSpec()
            .build();
    }

    /** No command or args: the image's own start command prepares the volume and runs dockerd. */
    static Pod pod(PodPlot plot, String hostImage) {
        Map<String, Quantity> resources = Map.of(
            "cpu", new Quantity(Integer.toString(plot.spec().cpuCores())),
            "memory", new Quantity(plot.spec().memoryMb() + "Mi"));
        return new PodBuilder()
            .withNewMetadata()
                .withName(plot.podName())
                .withLabels(labels(plot))
            .endMetadata()
            .withNewSpec()
                .withRestartPolicy("Never")
                .withAutomountServiceAccountToken(false)
                .addNewContainer()
                    .withName("grove")
                    .withImage(hostImage)
                    .withNewSecurityContext()
                        .withPrivileged(true)
                    .endSecurityContext()
                    .withNewResources()
                        .withRequests(resources)
                        .withLimits(resources)
                    .endResources()
                    .withNewReadinessProbe()
                        .withNewExec()
                            .withCommand("docker", "info")
                        .endExec()
                        .withPeriodSeconds(5)
                        .withTimeoutSeconds(10)
                    .endReadinessProbe()
                    .addNewVolumeMount()
                        .withName(VOLUME)
                        .withSubPath("workspaces")
                        .withMountPath(WORKSPACE_ROOT)
                    .endVolumeMount()
                    .addNewVolumeMount()
                        .withName(VOLUME)
                        .withSubPath("docker")
                        .withMountPath("/var/lib/docker")
                    .endVolumeMount()
                .endContainer()
                .addNewVolume()
                    .withName(VOLUME)
                    .withNewPersistentVolumeClaim()
                        .withClaimName(plot.podName())
                    .endPersistentVolumeClaim()
                .endVolume()
            .endSpec()
            .build();
    }

    private static Map<String, String> labels(PodPlot plot) {
        return Map.of(
            "orchard.dev/grove-id", plot.groveId().toString(),
            "orchard.dev/plot-id", plot.id().toString(),
            "orchard.dev/provider-id", plot.providerId().toString());
    }
}
