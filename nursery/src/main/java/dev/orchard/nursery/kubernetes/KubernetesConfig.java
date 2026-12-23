package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfiguration;
import dev.orchard.nursery.ProviderConfigurationException;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for the Kubernetes provider.
 *
 * @param namespace    where grove pods and volumes are created
 * @param hostImage    the grove host image the pods run
 * @param storageClass the volumes' StorageClass; null for the cluster default
 * @param kubeconfig   a kubeconfig file; null for the in-cluster ServiceAccount, then the environment's
 */
public record KubernetesConfig(String namespace, String hostImage, String storageClass, Path kubeconfig)
    implements ProviderConfiguration<KubernetesGroveProvider> {

    public KubernetesConfig {
        requireValue("namespace", namespace);
        requireValue("hostImage", hostImage);
        if (storageClass != null && storageClass.isBlank()) {
            storageClass = null;
        }
        if (kubeconfig != null && kubeconfig.toString().isBlank()) {
            kubeconfig = null;
        }
    }

    private static void requireValue(String key, String value) {
        if (value == null || value.isBlank()) {
            throw new ProviderConfigurationException(ProviderType.KUBERNETES.id(), "'" + key + "' is required");
        }
    }

    @Override
    public Map<String, Object> relocatingFields() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("namespace", namespace);
        fields.put("kubeconfig", kubeconfig);
        return fields;
    }
}
