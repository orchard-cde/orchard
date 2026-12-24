package dev.orchard.nursery.kubernetes;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfiguration;
import dev.orchard.nursery.ProviderConfigurationException;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for the Kubernetes provider.
 *
 * @param namespace      where grove pods and volumes are created
 * @param buildNamespace where build pods are created; blank for {@code <namespace>-build}
 * @param builderImage   the image build pods start from; blank for {@code ubuntu:26.04}
 * @param storageClass   the volumes' StorageClass; null for the cluster default
 * @param kubeconfig     a kubeconfig file; null for the in-cluster ServiceAccount, then the environment's
 */
// Instances stored by earlier releases still carry hostImage.
@JsonIgnoreProperties("hostImage")
public record KubernetesConfig(String namespace, String buildNamespace, String builderImage, String storageClass,
                               Path kubeconfig)
    implements ProviderConfiguration<KubernetesGroveProvider> {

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
        if (builderImage == null || builderImage.isBlank()) {
            builderImage = "ubuntu:26.04";
        }
        if (storageClass != null && storageClass.isBlank()) {
            storageClass = null;
        }
        if (kubeconfig != null && kubeconfig.toString().isBlank()) {
            kubeconfig = null;
        }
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
