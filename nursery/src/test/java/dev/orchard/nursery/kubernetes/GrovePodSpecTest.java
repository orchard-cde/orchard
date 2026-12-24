package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.DevcontainerSeed;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.nursery.kubernetes.PodDevcontainer.ImageConfig;
import io.kubernetes.client.custom.Quantity;
import io.kubernetes.client.openapi.JSON;
import io.kubernetes.client.openapi.models.V1Container;
import io.kubernetes.client.openapi.models.V1EnvVar;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1SeccompProfile;
import io.kubernetes.client.openapi.models.V1SecurityContext;
import io.kubernetes.client.openapi.models.V1Volume;
import io.kubernetes.client.openapi.models.V1VolumeMount;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class GrovePodSpecTest {

    private static final UUID PLOT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final String WORKSPACE = "/var/lib/orchard/workspaces/" + PLOT_ID;
    private static final PodPlot PLOT = new PodPlot(PLOT_ID, UUID.randomUUID(), UUID.randomUUID(), null,
        PlotState.GERMINATING, Instant.now(), null, Path.of(WORKSPACE), new ContainerSpec(2, 2048), null,
        "groves", "grove-" + PLOT_ID, 20);
    private static final KubernetesConfig CONFIG = new KubernetesConfig("groves", null, "builder:1", null, null);

    private static PodDevcontainer devcontainer(String label, ImageConfig image, DevcontainerSeed seed) {
        return PodDevcontainer.resolve(label, image, seed, PLOT_ID.toString(), "/workspaces/" + PLOT_ID);
    }

    private static PodDevcontainer devcontainer(String label) {
        return devcontainer(label, new ImageConfig(List.of("PATH=/usr/bin"), "", List.of("/entry", "arg")),
            DevcontainerSeed.devcontainer().build());
    }

    private static V1Container only(V1Pod pod) {
        assertThat(pod.getSpec().getContainers()).hasSize(1);
        return pod.getSpec().getContainers().getFirst();
    }

    private static Map<String, String> labels(String role) {
        return Map.of("orchard.dev/grove-id", PLOT.groveId().toString(), "orchard.dev/plot-id", PLOT_ID.toString(),
            "orchard.dev/provider-id", PLOT.providerId().toString(), "orchard.dev/role", role);
    }

    private static List<V1Pod> allPods() {
        return List.of(GrovePodSpec.buildPod(PLOT, CONFIG), GrovePodSpec.unpackPod(PLOT, CONFIG),
            GrovePodSpec.grovePod(PLOT, devcontainer("[]"), List.of("usr")));
    }

    @Test
    void noPodIsPrivilegedOrHoldsAServiceAccountToken() {
        for (V1Pod pod : allPods()) {
            assertThat(JSON.serialize(pod)).doesNotContain("privileged");
            assertThat(pod.getSpec().getAutomountServiceAccountToken()).isFalse();
            assertThat(pod.getSpec().getRestartPolicy()).isEqualTo("Never");
        }
    }

    /**
     * The build pod still serves the image while the unpack pod runs, so it asks for little and may use up
     * to the plot's size. RUN steps execute in buildkitd.
     */
    @Test
    void theBuildPodAsksForLittleAndMayUseThePlotsSize() {
        V1Pod pod = GrovePodSpec.buildPod(PLOT, CONFIG);
        var size = only(GrovePodSpec.grovePod(PLOT, devcontainer("[]"), List.of("usr"))).getResources();
        var buildkit = pod.getSpec().getInitContainers().getFirst().getResources();
        var builder = only(pod).getResources();

        assertThat(buildkit.getLimits()).containsAllEntriesOf(size.getLimits());
        assertThat(builder.getLimits()).containsAllEntriesOf(size.getLimits());
        // A node that does not isolate local storage offers no ephemeral-storage, so a pod asking for any
        // is never scheduled there. Left out, the request would be the limit.
        assertThat(buildkit.getRequests()).containsOnly(Map.entry("cpu", new Quantity("500m")),
            Map.entry("memory", new Quantity("1024Mi")), Map.entry("ephemeral-storage", new Quantity("0")));
        assertThat(builder.getRequests()).containsOnly(Map.entry("cpu", new Quantity("100m")),
            Map.entry("memory", new Quantity("256Mi")), Map.entry("ephemeral-storage", new Quantity("0")));
    }

    /** A repository's build writes to the node's disk, which the volume's size does not limit. */
    @Test
    void thePlantPodsUseOfTheNodesDiskIsBoundedByThePlotsDisk() {
        V1Pod build = GrovePodSpec.buildPod(PLOT, CONFIG);
        V1Pod unpack = GrovePodSpec.unpackPod(PLOT, CONFIG);

        assertThat(build.getSpec().getVolumes())
            .extracting(V1Volume::getName, v -> v.getEmptyDir().getSizeLimit())
            .containsExactly(tuple("shared", new Quantity("64Mi")),
                tuple("buildkit-state", new Quantity("60Gi")), tuple("out", new Quantity("40Gi")));
        // A pod's limit is its containers' together, and covers its emptyDirs.
        assertThat(build.getSpec().getInitContainers().getFirst().getResources().getLimits())
            .containsEntry("ephemeral-storage", new Quantity("60Gi"));
        assertThat(only(build).getResources().getLimits())
            .containsEntry("ephemeral-storage", new Quantity("65Gi"));
        assertThat(only(unpack).getResources().getLimits())
            .containsEntry("ephemeral-storage", new Quantity("62Gi"));
        assertThat(only(unpack).getResources().getRequests())
            .containsEntry("ephemeral-storage", new Quantity("0"));
        // The grove's filesystem is its volume; evicting it would lose the pod.
        assertThat(only(GrovePodSpec.grovePod(PLOT, devcontainer("[]"), List.of("usr"))).getResources().getLimits())
            .doesNotContainKey("ephemeral-storage");
    }

    /** Kubernetes refuses a request above its limit. */
    @Test
    void theBuildPodsRequestsNeverExceedASmallPlotsLimits() {
        PodPlot small = new PodPlot(PLOT_ID, PLOT.groveId(), PLOT.providerId(), null, PlotState.GERMINATING,
            Instant.now(), null, Path.of(WORKSPACE), new ContainerSpec(1, 128), null, "groves",
            PLOT.podName(), 20);
        V1Pod pod = GrovePodSpec.buildPod(small, CONFIG);

        assertThat(pod.getSpec().getInitContainers().getFirst().getResources().getRequests()).contains(
            Map.entry("cpu", new Quantity("500m")), Map.entry("memory", new Quantity("128Mi")));
        assertThat(only(pod).getResources().getRequests()).contains(
            Map.entry("cpu", new Quantity("100m")), Map.entry("memory", new Quantity("128Mi")));
    }

    /** A local volume stays on the node the unpack pod lands on, which must then have room for the grove. */
    @Test
    void theUnpackPodAsksForWhatTheGrovePodWill() {
        var unpack = only(GrovePodSpec.unpackPod(PLOT, CONFIG)).getResources();
        var grove = only(GrovePodSpec.grovePod(PLOT, devcontainer("[]"), List.of("usr"))).getResources();

        assertThat(unpack.getRequests()).containsAllEntriesOf(grove.getRequests());
        assertThat(unpack.getLimits()).containsAllEntriesOf(grove.getLimits());
    }

    @Test
    void theBuildPodRunsRootlessBuildKitBesideTheBuilder() {
        V1Pod pod = GrovePodSpec.buildPod(PLOT, CONFIG);

        assertThat(pod.getMetadata().getName()).isEqualTo("grove-" + PLOT_ID + "-build");
        assertThat(pod.getMetadata().getNamespace()).isEqualTo("groves-build");
        assertThat(pod.getMetadata().getLabels()).isEqualTo(labels("build"));
        assertThat(pod.getSpec().getActiveDeadlineSeconds()).isEqualTo(3600);

        V1Container buildkit = pod.getSpec().getInitContainers().getFirst();
        assertThat(buildkit.getName()).isEqualTo("buildkitd");
        assertThat(buildkit.getImage()).isEqualTo("moby/buildkit:v0.35.2-rootless");
        assertThat(buildkit.getRestartPolicy()).isEqualTo("Always");
        assertThat(buildkit.getCommand()).isEmpty();
        assertThat(buildkit.getArgs()).containsExactly("--addr", "unix:///shared/buildkitd.sock",
            "--oci-worker-no-process-sandbox");
        assertThat(buildkit.getStartupProbe().getExec().getCommand()).containsExactly(
            "buildctl", "--addr", "unix:///shared/buildkitd.sock", "debug", "workers");
        V1SecurityContext security = buildkit.getSecurityContext();
        assertThat(security.getRunAsUser()).isEqualTo(1000);
        assertThat(security.getRunAsGroup()).isEqualTo(1000);
        assertThat(security.getSeccompProfile().getType()).isEqualTo("Unconfined");
        assertThat(security.getAppArmorProfile().getType()).isEqualTo("Unconfined");
        assertThat(security.getCapabilities().getDrop()).containsExactly("ALL");
        assertThat(security.getCapabilities().getAdd()).containsExactly("SETUID", "SETGID");
        assertThat(security.getAllowPrivilegeEscalation()).isTrue();
        assertThat(buildkit.getVolumeMounts()).extracting(V1VolumeMount::getName, V1VolumeMount::getMountPath)
            .containsExactly(tuple("shared", "/shared"),
                tuple("buildkit-state", "/home/user/.local/share/buildkit"));

        V1Container builder = only(pod);
        assertThat(builder.getName()).isEqualTo("builder");
        assertThat(builder.getImage()).isEqualTo("builder:1");
        assertThat(builder.getCommand()).containsExactly("sleep", "infinity");
        assertThat(builder.getEnv()).extracting(V1EnvVar::getName, V1EnvVar::getValue)
            .containsExactly(tuple("HOME", "/root"));
        assertThat(builder.getSecurityContext()).isEqualTo(new V1SecurityContext()
            .runAsUser(0L)
            .runAsGroup(0L)
            .seccompProfile(builder.getSecurityContext().getSeccompProfile()));
        assertThat(builder.getSecurityContext().getSeccompProfile().getType()).isEqualTo("RuntimeDefault");
        Map<String, Quantity> resources = Map.of("cpu", new Quantity("2"), "memory", new Quantity("2048Mi"));
        assertThat(builder.getResources().getLimits()).containsAllEntriesOf(resources);
        assertThat(builder.getVolumeMounts()).extracting(V1VolumeMount::getName, V1VolumeMount::getMountPath)
            .containsExactly(tuple("shared", "/shared"), tuple("out", "/out"));
        assertThat(pod.getSpec().getVolumes()).extracting(V1Volume::getName)
            .containsExactly("shared", "buildkit-state", "out");
        assertThat(pod.getSpec().getVolumes()).allSatisfy(v -> assertThat(v.getEmptyDir()).isNotNull());
    }

    /** {@code sleep} as PID 1 ignores SIGTERM, so a deletion would take the whole grace period. */
    @Test
    void thePlantPodsAreNotWaitedForOnDeletion() {
        assertThat(GrovePodSpec.buildPod(PLOT, CONFIG).getSpec().getTerminationGracePeriodSeconds()).isEqualTo(1);
        assertThat(GrovePodSpec.unpackPod(PLOT, CONFIG).getSpec().getTerminationGracePeriodSeconds()).isEqualTo(1);
    }

    @Test
    void theUnpackPodMountsTheGroveVolume() {
        V1Pod pod = GrovePodSpec.unpackPod(PLOT, CONFIG);

        assertThat(pod.getMetadata().getName()).isEqualTo("grove-" + PLOT_ID + "-unpack");
        assertThat(pod.getMetadata().getNamespace()).isEqualTo("groves");
        assertThat(pod.getMetadata().getLabels()).isEqualTo(labels("unpack"));
        assertThat(pod.getSpec().getActiveDeadlineSeconds()).isEqualTo(3600);
        V1Container unpacker = only(pod);
        assertThat(unpacker.getImage()).isEqualTo("builder:1");
        assertThat(unpacker.getCommand()).containsExactly("sleep", "infinity");
        assertThat(unpacker.getSecurityContext().getRunAsUser()).isZero();
        assertThat(unpacker.getSecurityContext().getCapabilities()).isNull();
        assertThat(unpacker.getSecurityContext().getSeccompProfile().getType()).isEqualTo("RuntimeDefault");
        assertThat(unpacker.getVolumeMounts()).extracting(V1VolumeMount::getMountPath).containsExactly("/v");
        assertThat(pod.getSpec().getVolumes().getFirst().getPersistentVolumeClaim().getClaimName())
            .isEqualTo("grove-" + PLOT_ID);
    }

    @Test
    void theGrovePodIsThePauseImageWithOnlyAUserAndTheDefaultSeccompProfileSet() {
        V1Pod pod = GrovePodSpec.grovePod(PLOT, devcontainer("[]"), List.of("usr"));

        assertThat(pod.getMetadata().getName()).isEqualTo("grove-" + PLOT_ID);
        assertThat(pod.getMetadata().getNamespace()).isEqualTo("groves");
        assertThat(pod.getMetadata().getLabels()).isEqualTo(labels("grove"));
        assertThat(pod.getSpec().getActiveDeadlineSeconds()).isNull();
        assertThat(pod.getSpec().getShareProcessNamespace()).isNull();
        assertThat(pod.getSpec().getSecurityContext()).isNull();
        V1Container grove = only(pod);
        assertThat(grove.getName()).isEqualTo("grove");
        assertThat(grove.getImage()).startsWith("registry.k8s.io/pause:");
        assertThat(grove.getSecurityContext()).isEqualTo(new V1SecurityContext().runAsUser(0L).runAsGroup(0L)
            .seccompProfile(new V1SeccompProfile().type("RuntimeDefault")));
        assertThat(grove.getResources().getLimits())
            .isEqualTo(Map.of("cpu", new Quantity("2"), "memory", new Quantity("2048Mi")));
        assertThat(grove.getResources().getRequests()).isEqualTo(grove.getResources().getLimits());
    }

    @Test
    void theRootfsTheWorkspaceAndTheMountsComeFromTheVolume() {
        String label = "[{\"mounts\":[\"src=a,dst=/var/lib/tool\",\"src=b,dst=/opt/ro,readonly\","
            + "\"type=tmpfs,dst=/scratch\"]}]";

        V1Pod pod = GrovePodSpec.grovePod(PLOT, devcontainer(label),
            List.of("bin", "dev", "etc", "proc", "sys", "usr", ".orchard"));

        assertThat(only(pod).getVolumeMounts())
            .extracting(V1VolumeMount::getMountPath, V1VolumeMount::getName, V1VolumeMount::getSubPath,
                V1VolumeMount::getReadOnly)
            .containsExactlyInAnyOrder(
                tuple("/bin", "grove", "rootfs/bin", null),
                tuple("/etc", "grove", "rootfs/etc", null),
                tuple("/usr", "grove", "rootfs/usr", null),
                tuple("/.orchard", "grove", "rootfs/.orchard", null),
                tuple(WORKSPACE, "grove", "workspace", null),
                tuple("/workspaces/" + PLOT_ID, "grove", "workspace", null),
                tuple("/var/lib/tool", "grove", "mounts/0", null),
                tuple("/opt/ro", "grove", "mounts/1", true),
                tuple("/scratch", "tmpfs-0", null, null),
                tuple("/dev/shm", "shm", null, null));
        assertThat(pod.getSpec().getVolumes()).extracting(V1Volume::getName)
            .containsExactly("grove", "tmpfs-0", "shm");
        assertThat(pod.getSpec().getVolumes().getFirst().getPersistentVolumeClaim().getClaimName())
            .isEqualTo("grove-" + PLOT_ID);
        assertThat(pod.getSpec().getVolumes().subList(1, 3))
            .allSatisfy(v -> assertThat(v.getEmptyDir().getMedium()).isEqualTo("Memory"))
            .allSatisfy(v -> assertThat(v.getEmptyDir().getSizeLimit()).isNull());
    }

    @Test
    void aMountAtAPathAlreadyMountedReplacesIt() {
        DevcontainerSeed seed = DevcontainerSeed.devcontainer()
            .workspaceFolder(WORKSPACE + "/")
            .runArgs(List.of("--shm-size=1g"))
            .build();
        PodDevcontainer devcontainer = devcontainer(
            "[{\"mounts\":[\"src=a,dst=/home/\",\"type=tmpfs,dst=/dev/shm\"]}]",
            new ImageConfig(List.of(), "", List.of()), seed);

        V1Pod pod = GrovePodSpec.grovePod(PLOT, devcontainer, List.of("home"));

        assertThat(only(pod).getVolumeMounts())
            .extracting(V1VolumeMount::getMountPath, V1VolumeMount::getName, V1VolumeMount::getSubPath)
            .containsExactlyInAnyOrder(tuple("/home", "grove", "mounts/0"), tuple(WORKSPACE, "grove", "workspace"),
                tuple("/dev/shm", "shm", null));
        assertThat(pod.getSpec().getVolumes()).extracting(V1Volume::getName).containsExactly("grove", "shm");
        assertThat(pod.getSpec().getVolumes().getLast().getEmptyDir().getSizeLimit())
            .isEqualTo(new Quantity(Long.toString(1L << 30)));
    }

    @Test
    void theCommandRunsFeatureEntrypointsAndStaysUp() {
        V1Container grove = only(GrovePodSpec.grovePod(PLOT,
            devcontainer("[{\"entrypoint\":\"/init-a\"},{\"entrypoint\":\"/init-b\"}]"), List.of()));

        assertThat(grove.getCommand()).containsExactly("/bin/sh", "-c", """
            trap "exit 0" 15
            (
            /init-a
            )
            (
            /init-b
            )
            exec "$$@"
            while sleep 1 & wait $$!; do :; done""", "-");
        assertThat(grove.getArgs()).isEmpty();
    }

    @Test
    void theImagesCommandFollowsWhenItIsNotOverridden() {
        V1Container grove = only(GrovePodSpec.grovePod(PLOT, devcontainer("[{\"overrideCommand\":false}]"),
            List.of()));

        assertThat(grove.getCommand()).startsWith("/bin/sh", "-c").endsWith("-", "/entry", "arg").hasSize(6);
    }

    @ParameterizedTest
    @ValueSource(strings = {"vscode", "1000", "root:docker", "0:5"})
    void aNonRootContainerUserIsSwitchedToByEnter(String user) {
        V1Container grove = only(GrovePodSpec.grovePod(PLOT,
            devcontainer("[{\"containerUser\":\"" + user + "\"}]"), List.of()));

        assertThat(grove.getCommand()).startsWith("/.orchard/enter", "-u", user, "/bin/sh", "-c");
    }

    @ParameterizedTest
    @ValueSource(strings = {"root", "0", "root:root", "0:0", "root:0"})
    void aRootContainerUserNeedsNoSwitch(String user) {
        V1Container grove = only(GrovePodSpec.grovePod(PLOT,
            devcontainer("[{\"containerUser\":\"" + user + "\"}]"), List.of()));

        assertThat(grove.getCommand()).startsWith("/bin/sh", "-c");
    }

    /** Docker passes these through; Kubernetes expands {@code $(NAME)} and collapses {@code $$}. */
    @Test
    void dollarsSurviveKubernetesExpansion() {
        PodDevcontainer devcontainer = devcontainer("[{\"overrideCommand\":false}]",
            new ImageConfig(List.of("A=x", "B=$(A) $$ $A"), "", List.of("echo", "$(A)")),
            DevcontainerSeed.devcontainer().build());

        V1Container grove = only(GrovePodSpec.grovePod(PLOT, devcontainer, List.of()));

        assertThat(grove.getEnv()).extracting(V1EnvVar::getName, V1EnvVar::getValue)
            .containsExactly(tuple("A", "x"), tuple("B", "$$(A) $$$$ $$A"));
        assertThat(grove.getCommand()).endsWith("echo", "$$(A)");
    }

    @Test
    void initSharesTheProcessNamespace() {
        V1Pod pod = GrovePodSpec.grovePod(PLOT, devcontainer("[{\"init\":true}]"), List.of());

        assertThat(pod.getSpec().getShareProcessNamespace()).isTrue();
    }

    /** A feature's entrypoint needs privileges a pod does not have, and the grove must still run. */
    @ParameterizedTest
    @ValueSource(strings = {"exit 1", "set -e; false", "exec /nonexistent", ". /nonexistent", "false"})
    void aFailingEntrypointDoesNotStopTheGrove(String entrypoint) throws Exception {
        List<String> command = only(GrovePodSpec.grovePod(PLOT,
            devcontainer("[{\"entrypoint\":\"" + entrypoint + "\"},{\"entrypoint\":\"echo second\"}]"),
            List.of("usr"))).getCommand();
        // The script as Kubernetes hands it to the shell, with a command that ends in place of the loop.
        Process process = new ProcessBuilder("sh", "-c", command.get(2).replace("$$", "$"), "-", "echo", "up")
            .redirectError(ProcessBuilder.Redirect.DISCARD).start();

        assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("second\nup\n");
        assertThat(process.waitFor()).isZero();
    }
}
