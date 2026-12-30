package dev.orchard.nursery.kubernetes;

import io.kubernetes.client.openapi.models.V1ConfigMapVolumeSource;
import io.kubernetes.client.openapi.models.V1Volume;
import io.kubernetes.client.openapi.models.V1VolumeMount;

import java.util.List;

/**
 * Points a plant pod's BuildKit at the Woodshed image cache. The mirror config is a ConfigMap that the
 * deployment renders from the same Woodshed settings, so Orchard only mounts it and passes its path.
 */
final class WoodshedBuildKit {

    static final String VOLUME = "buildkit-mirror";
    static final String MOUNT = "/etc/buildkit-mirror";

    /** The ConfigMap a plant pod mounts, and the key that holds its buildkitd config. */
    record Mirror(String configMap, String key) {

        /** The argument that makes BuildKit read the mounted config. */
        List<String> arguments() {
            return List.of("--config", MOUNT + "/" + key);
        }

        V1VolumeMount mount() {
            return new V1VolumeMount().name(VOLUME).mountPath(MOUNT).readOnly(true);
        }

        V1Volume volume() {
            return new V1Volume().name(VOLUME).configMap(new V1ConfigMapVolumeSource().name(configMap));
        }
    }

    /**
     * Checks that Woodshed answers {@code /v2/} within 5 s. The exit status is the answer: zero when it did.
     * No shell, so the URL is one argument.
     */
    static List<String> probe(String url) {
        return List.of("wget", "-q", "-O", "/dev/null", "-T", "5", url + "/v2/");
    }

    private WoodshedBuildKit() {}
}
