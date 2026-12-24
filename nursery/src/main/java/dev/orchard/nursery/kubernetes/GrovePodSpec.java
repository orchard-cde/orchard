package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.PodPlot;
import io.kubernetes.client.custom.Quantity;
import io.kubernetes.client.openapi.models.V1AppArmorProfile;
import io.kubernetes.client.openapi.models.V1Capabilities;
import io.kubernetes.client.openapi.models.V1Container;
import io.kubernetes.client.openapi.models.V1EmptyDirVolumeSource;
import io.kubernetes.client.openapi.models.V1EnvVar;
import io.kubernetes.client.openapi.models.V1ExecAction;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaim;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaimSpec;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaimVolumeSource;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1PodSpec;
import io.kubernetes.client.openapi.models.V1Probe;
import io.kubernetes.client.openapi.models.V1ResourceRequirements;
import io.kubernetes.client.openapi.models.V1SeccompProfile;
import io.kubernetes.client.openapi.models.V1SecurityContext;
import io.kubernetes.client.openapi.models.V1Volume;
import io.kubernetes.client.openapi.models.V1VolumeMount;
import io.kubernetes.client.openapi.models.V1VolumeResourceRequirements;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The Kubernetes objects behind one {@link PodPlot}. */
final class GrovePodSpec {

    static final String WORKSPACE_ROOT = "/var/lib/orchard/workspaces";

    private static final String VOLUME = "grove";
    private static final String BUILDKIT_IMAGE = "moby/buildkit:v0.35.2-rootless";
    private static final String BUILDKIT_SOCKET = "unix:///shared/buildkitd.sock";
    private static final String PAUSE_IMAGE = "registry.k8s.io/pause:3.10.1";
    private static final String ENTER = "/.orchard/enter";
    /** Covers a plant that fails before the provider can delete its pods. */
    private static final long PLANT_DEADLINE_SECONDS = 3600;
    /** A sleeper ignores SIGTERM. Not zero, which would let the volume's next pod start beside it. */
    private static final long SLEEPER_GRACE_SECONDS = 1;
    /**
     * Nothing: a node that does not isolate local storage offers no {@code ephemeral-storage}, so a pod
     * asking for any is never scheduled there.
     */
    private static final Quantity PLANT_DISK_REQUEST = new Quantity("0");
    /** The builder's tools and caches, beside what grows with the plot. */
    private static final int BUILDER_TOOLS_GB = 5;
    private static final int UNPACKER_TOOLS_GB = 2;
    /** Top-level directories the runtime provides. */
    private static final Set<String> RUNTIME_DIRS = Set.of("proc", "sys", "dev");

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

    /**
     * Where the image is built: the devcontainer CLI beside a rootless BuildKit, which needs seccomp and
     * AppArmor unconfined to make its user namespace.
     *
     * <p>The node's disk it may use is bounded in multiples of the plot's disk, which the built image has
     * to fit: three for BuildKit's layers and cache, two for the exported image and its extracted layout,
     * and one for the clone.
     */
    static V1Pod buildPod(PodPlot plot, KubernetesConfig config) {
        int buildkitGb = 3 * plot.diskGb();
        int outGb = 2 * plot.diskGb();
        V1Container buildkit = new V1Container()
            .name("buildkitd")
            .image(BUILDKIT_IMAGE)
            .restartPolicy("Always")
            .args(List.of("--addr", BUILDKIT_SOCKET, "--oci-worker-no-process-sandbox"))
            .securityContext(new V1SecurityContext()
                .runAsUser(1000L)
                .runAsGroup(1000L)
                .allowPrivilegeEscalation(true)
                .capabilities(new V1Capabilities().drop(List.of("ALL")).add(List.of("SETUID", "SETGID")))
                .seccompProfile(new V1SeccompProfile().type("Unconfined"))
                .appArmorProfile(new V1AppArmorProfile().type("Unconfined")))
            .startupProbe(new V1Probe()
                .exec(new V1ExecAction().command(
                    List.of("buildctl", "--addr", BUILDKIT_SOCKET, "debug", "workers")))
                .periodSeconds(2)
                .timeoutSeconds(10)
                .failureThreshold(60))
            // RUN steps execute here.
            .resources(buildResources(plot, 500, 1024, buildkitGb))
            .volumeMounts(List.of(
                new V1VolumeMount().name("shared").mountPath("/shared"),
                new V1VolumeMount().name("buildkit-state").mountPath("/home/user/.local/share/buildkit")));
        V1Container builder = sleeper("builder", config)
            // Rootless BuildKit's client needs it, and an exec does not set it.
            .env(List.of(new V1EnvVar().name("HOME").value("/root")))
            // The pod's limit, both containers' together, also covers the emptyDirs.
            .resources(buildResources(plot, 100, 256, outGb + plot.diskGb() + BUILDER_TOOLS_GB))
            .volumeMounts(List.of(
                new V1VolumeMount().name("shared").mountPath("/shared"),
                new V1VolumeMount().name("out").mountPath("/out")));
        return pod(plot, "-build", config.buildNamespace(), "build", new V1PodSpec()
            .activeDeadlineSeconds(PLANT_DEADLINE_SECONDS)
            .terminationGracePeriodSeconds(SLEEPER_GRACE_SECONDS)
            .initContainers(List.of(buildkit))
            .containers(List.of(builder))
            .volumes(List.of(
                // BuildKit's socket.
                diskVolume("shared", new Quantity("64Mi")),
                diskVolume("buildkit-state", gib(buildkitGb)),
                diskVolume("out", gib(outGb)))));
    }

    /** Unpacks the built image onto the grove volume, at {@code /v}. */
    static V1Pod unpackPod(PodPlot plot, KubernetesConfig config) {
        V1Container unpacker = sleeper("unpacker", config)
            // As the grove pod's, so that a local volume is not bound to a node without room for it.
            // On the node's disk it holds the image archive, its layout and the workspace archive.
            .resources(diskBounded(resources(plot), 3 * plot.diskGb() + UNPACKER_TOOLS_GB))
            .volumeMounts(List.of(new V1VolumeMount().name(VOLUME).mountPath("/v")));
        return pod(plot, "-unpack", plot.namespace(), "unpack", new V1PodSpec()
            .activeDeadlineSeconds(PLANT_DEADLINE_SECONDS)
            .terminationGracePeriodSeconds(SLEEPER_GRACE_SECONDS)
            .containers(List.of(unpacker))
            .volumes(List.of(groveVolume(plot))));
    }

    /**
     * The grove itself: the pause image, shadowed by the unpacked filesystem on the volume.
     *
     * @param rootDirs the filesystem's top-level directories
     */
    static V1Pod grovePod(PodPlot plot, PodDevcontainer devcontainer, List<String> rootDirs) {
        // Keyed by path, since Kubernetes refuses two mounts at one: the later replaces the earlier.
        Map<String, V1VolumeMount> mounts = new LinkedHashMap<>();
        Map<String, V1Volume> memory = new LinkedHashMap<>();
        for (String dir : rootDirs) {
            if (!RUNTIME_DIRS.contains(dir)) {
                mount(mounts, "/" + dir, VOLUME, "rootfs/" + dir);
            }
        }
        mount(mounts, plot.workspacePath().toString(), VOLUME, "workspace");
        mount(mounts, devcontainer.workspaceFolder(), VOLUME, "workspace");
        List<PodDevcontainer.VolumeMount> volumeMounts = devcontainer.volumeMounts();
        for (int n = 0; n < volumeMounts.size(); n++) {
            V1VolumeMount mount = mount(mounts, volumeMounts.get(n).target(), VOLUME, "mounts/" + n);
            if (volumeMounts.get(n).readOnly()) {
                mount.readOnly(true);
            }
        }
        List<String> tmpfs = devcontainer.tmpfsMounts();
        for (int n = 0; n < tmpfs.size(); n++) {
            mount(mounts, tmpfs.get(n), "tmpfs-" + n, null);
            memory.put("tmpfs-" + n, memoryVolume("tmpfs-" + n, null));
        }
        mount(mounts, "/dev/shm", "shm", null);
        Long shmSize = devcontainer.shmSizeBytes();
        memory.put("shm", memoryVolume("shm", shmSize == null ? null : new Quantity(Long.toString(shmSize))));
        // A tmpfs at /dev/shm has just been replaced.
        memory.keySet().retainAll(mounts.values().stream().map(V1VolumeMount::getName).collect(Collectors.toSet()));

        V1Container grove = new V1Container()
            .name("grove")
            .image(PAUSE_IMAGE)
            // The pause image's own user is 65535; enter switches from root to the wanted one.
            .securityContext(new V1SecurityContext()
                .runAsUser(0L)
                .runAsGroup(0L)
                // As docker filters a container grove; Kubernetes' own default is unconfined.
                .seccompProfile(new V1SeccompProfile().type("RuntimeDefault")))
            .command(groveCommand(devcontainer).stream().map(GrovePodSpec::unexpanded).toList())
            .env(devcontainer.env().entrySet().stream()
                .map(v -> new V1EnvVar().name(v.getKey()).value(unexpanded(v.getValue())))
                .toList())
            .resources(resources(plot))
            .volumeMounts(List.copyOf(mounts.values()));
        return pod(plot, "", plot.namespace(), "grove", new V1PodSpec()
            .shareProcessNamespace(devcontainer.init() ? true : null)
            .containers(List.of(grove))
            .volumes(Stream.concat(Stream.of(groveVolume(plot)), memory.values().stream()).toList()));
    }

    /** As the devcontainer CLI starts a container ({@code singleContainer.ts}). */
    private static List<String> groveCommand(PodDevcontainer devcontainer) {
        StringBuilder script = new StringBuilder("trap \"exit 0\" 15\n");
        // A subshell each: a feature's entrypoint may need privileges, and its failing must not end this shell.
        devcontainer.entrypoints().forEach(entrypoint -> script.append("(\n").append(entrypoint).append("\n)\n"));
        script.append("exec \"$@\"\nwhile sleep 1 & wait $!; do :; done");

        List<String> command = new ArrayList<>();
        String user = devcontainer.containerUser();
        if (!isRoot(user)) {
            command.addAll(List.of(ENTER, "-u", user));
        }
        command.addAll(List.of("/bin/sh", "-c", script.toString(), "-"));
        if (!devcontainer.overrideCommand()) {
            command.addAll(devcontainer.imageCommand());
        }
        return command;
    }

    /** Whether {@code user}, a name, number or {@code user:group}, is what the grove pod already runs as. */
    private static boolean isRoot(String user) {
        return Arrays.stream(user.split(":", -1)).allMatch(part -> part.equals("root") || part.equals("0"));
    }

    /** Escapes what Kubernetes would otherwise expand in a command or a variable's value. */
    private static String unexpanded(String value) {
        return value.replace("$", "$$");
    }

    private static V1VolumeMount mount(Map<String, V1VolumeMount> mounts, String path, String volume,
                                       String subPath) {
        String mountPath = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        V1VolumeMount mount = new V1VolumeMount().name(volume).mountPath(mountPath).subPath(subPath);
        mounts.put(mountPath, mount);
        return mount;
    }

    private static V1Volume memoryVolume(String name, Quantity sizeLimit) {
        return new V1Volume()
            .name(name)
            .emptyDir(new V1EmptyDirVolumeSource().medium("Memory").sizeLimit(sizeLimit));
    }

    private static V1Volume diskVolume(String name, Quantity sizeLimit) {
        return new V1Volume().name(name).emptyDir(new V1EmptyDirVolumeSource().sizeLimit(sizeLimit));
    }

    private static Quantity gib(int size) {
        return new Quantity(size + "Gi");
    }

    private static V1Volume groveVolume(PodPlot plot) {
        return new V1Volume()
            .name(VOLUME)
            .persistentVolumeClaim(new V1PersistentVolumeClaimVolumeSource().claimName(plot.podName()));
    }

    /** A root container of the builder image that waits to be exec'd into. */
    private static V1Container sleeper(String name, KubernetesConfig config) {
        return new V1Container()
            .name(name)
            .image(config.builderImage())
            .command(List.of("sleep", "infinity"))
            .securityContext(new V1SecurityContext()
                .runAsUser(0L)
                .runAsGroup(0L)
                .seccompProfile(new V1SeccompProfile().type("RuntimeDefault")));
    }

    private static V1ResourceRequirements resources(PodPlot plot) {
        Map<String, Quantity> resources = Map.of(
            "cpu", new Quantity(Integer.toString(plot.spec().cpuCores())),
            "memory", new Quantity(plot.spec().memoryMb() + "Mi"));
        return new V1ResourceRequirements().requests(resources).limits(resources);
    }

    /**
     * The plot's size as the limit, but little requested: the build pod still serves the image while the
     * unpack pod, which asks for the plot's size, runs.
     */
    private static V1ResourceRequirements buildResources(PodPlot plot, int milliCpus, int memoryMb, int diskGb) {
        V1ResourceRequirements size = resources(plot).requests(Map.of(
            "cpu", new Quantity(Math.min(milliCpus, plot.spec().cpuCores() * 1000) + "m"),
            "memory", new Quantity(Math.min(memoryMb, plot.spec().memoryMb()) + "Mi")));
        return diskBounded(size, diskGb);
    }

    /** {@code size} with a limit on the node's disk the container may use, and {@link #PLANT_DISK_REQUEST}. */
    private static V1ResourceRequirements diskBounded(V1ResourceRequirements size, int limitGb) {
        // Copied, since resources() gives requests and limits one immutable map. A request left out
        // would default to the limit.
        Map<String, Quantity> requests = new LinkedHashMap<>(size.getRequests());
        requests.put("ephemeral-storage", PLANT_DISK_REQUEST);
        Map<String, Quantity> limits = new LinkedHashMap<>(size.getLimits());
        limits.put("ephemeral-storage", gib(limitGb));
        return new V1ResourceRequirements().requests(requests).limits(limits);
    }

    private static V1Pod pod(PodPlot plot, String suffix, String namespace, String role, V1PodSpec spec) {
        V1ObjectMeta metadata = metadata(plot).name(plot.podName() + suffix).namespace(namespace);
        Map<String, String> labels = new LinkedHashMap<>(metadata.getLabels());
        labels.put("orchard.dev/role", role);
        return new V1Pod()
            .apiVersion("v1")
            .kind("Pod")
            .metadata(metadata.labels(labels))
            .spec(spec.restartPolicy("Never").automountServiceAccountToken(false));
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
