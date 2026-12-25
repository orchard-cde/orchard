package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfiguration;
import dev.orchard.nursery.ProviderConfigurationException;
import dev.orchard.vine.KubernetesRetry;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for the Kubernetes provider.
 *
 * <p>The default images are floating tags, so what they name changes without a change here.
 *
 * @param namespace                where grove pods and volumes are created
 * @param buildNamespace           where build pods are created; blank for {@code <namespace>-build}
 * @param builderImage             the image build and unpack pods start from; blank for {@code ubuntu:latest}
 * @param buildkitImage            the build pod's rootless BuildKit; blank for {@code moby/buildkit:rootless}
 * @param pauseImage               the grove pod's image, shadowed by the volume; blank for
 *                                 {@code registry.k8s.io/pause:3.10.1}
 * @param storageClass             the volumes' StorageClass; null for the cluster default
 * @param kubeconfig               a kubeconfig file; null for the in-cluster ServiceAccount, then the environment's
 * @param readyTimeoutSeconds      for each pod to become Ready; null for 300
 * @param setupTimeoutSeconds      for installing a plant pod's tools, and for reading a compose project;
 *                                 null for 900
 * @param buildTimeoutSeconds      for each build, transfer or lifecycle command, and how long the build and
 *                                 unpack pods may live; null for 3600
 * @param deleteTimeoutSeconds     for a deleted pod or claim to be gone; null for 120
 * @param closeDrainTimeoutSeconds for work in flight when the provider is closed; null for 600
 * @param apiRetries               how many times an API call that may be made again is repeated; null for 5, 0 for never
 * @param apiRetryDelayMillis      the wait before the first repeat, which each later one doubles; null for 100
 * @param apiRetryTimeoutSeconds   no repeat's wait starts that would take a call past this; null for 8
 */
public record KubernetesConfig(String namespace, String buildNamespace, String builderImage, String buildkitImage,
                               String pauseImage, String storageClass, Path kubeconfig, Integer readyTimeoutSeconds,
                               Integer setupTimeoutSeconds, Integer buildTimeoutSeconds,
                               Integer deleteTimeoutSeconds, Integer closeDrainTimeoutSeconds, Integer apiRetries,
                               Integer apiRetryDelayMillis, Integer apiRetryTimeoutSeconds)
    implements ProviderConfiguration<KubernetesGroveProvider> {

    static final String DEFAULT_BUILDER_IMAGE = "ubuntu:latest";
    /** {@code scripts/setup-kind-e2e.sh} reads this line. */
    static final String DEFAULT_BUILDKIT_IMAGE = "moby/buildkit:rootless";
    /** Versioned: the image's {@code latest} tag is an old, single-architecture one. */
    static final String DEFAULT_PAUSE_IMAGE = "registry.k8s.io/pause:3.10.1";

    public KubernetesConfig {
        if (namespace == null || namespace.isBlank()) {
            throw new ProviderConfigurationException(ProviderType.KUBERNETES.id(), "'namespace' is required");
        }
        if (buildNamespace == null || buildNamespace.isBlank()) {
            buildNamespace = namespace + "-build";
        }
        if (buildNamespace.length() > 63) {
            throw new ProviderConfigurationException(ProviderType.KUBERNETES.id(), "'buildNamespace' "
                + buildNamespace + " is longer than the 63 characters Kubernetes allows: set a shorter one");
        }
        builderImage = orDefault(builderImage, DEFAULT_BUILDER_IMAGE);
        buildkitImage = orDefault(buildkitImage, DEFAULT_BUILDKIT_IMAGE);
        pauseImage = orDefault(pauseImage, DEFAULT_PAUSE_IMAGE);
        if (storageClass != null && storageClass.isBlank()) {
            storageClass = null;
        }
        if (kubeconfig != null && kubeconfig.toString().isBlank()) {
            kubeconfig = null;
        }
        readyTimeoutSeconds = seconds("readyTimeoutSeconds", readyTimeoutSeconds, 300);
        setupTimeoutSeconds = seconds("setupTimeoutSeconds", setupTimeoutSeconds, 900);
        buildTimeoutSeconds = seconds("buildTimeoutSeconds", buildTimeoutSeconds, 3600);
        deleteTimeoutSeconds = seconds("deleteTimeoutSeconds", deleteTimeoutSeconds, 120);
        closeDrainTimeoutSeconds = seconds("closeDrainTimeoutSeconds", closeDrainTimeoutSeconds, 600);
        if (apiRetries == null) {
            apiRetries = KubernetesRetry.DEFAULT.retries();
        } else if (apiRetries < 0) {
            throw new ProviderConfigurationException(ProviderType.KUBERNETES.id(),
                "'apiRetries' must not be negative, was " + apiRetries);
        }
        apiRetryDelayMillis = positive("apiRetryDelayMillis", apiRetryDelayMillis,
            (int) KubernetesRetry.DEFAULT.firstDelay().toMillis(), "milliseconds");
        apiRetryTimeoutSeconds = seconds("apiRetryTimeoutSeconds", apiRetryTimeoutSeconds,
            (int) KubernetesRetry.DEFAULT.timeout().toSeconds());
    }

    KubernetesRetry retry() {
        return new KubernetesRetry(apiRetries, Duration.ofMillis(apiRetryDelayMillis),
            Duration.ofSeconds(apiRetryTimeoutSeconds));
    }

    private static String orDefault(String image, String fallback) {
        return image == null || image.isBlank() ? fallback : image;
    }

    private static int seconds(String field, Integer value, int fallback) {
        return positive(field, value, fallback, "seconds");
    }

    private static int positive(String field, Integer value, int fallback, String unit) {
        if (value == null) {
            return fallback;
        }
        if (value <= 0) {
            throw new ProviderConfigurationException(ProviderType.KUBERNETES.id(),
                "'" + field + "' must be a positive number of " + unit + ", was " + value);
        }
        return value;
    }

    @Override
    public Map<String, Object> relocatingFields() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("namespace", namespace);
        fields.put("buildNamespace", buildNamespace);
        fields.put("kubeconfig", kubeconfig);
        return fields;
    }
}
