package dev.orchard.core.model;

import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * The provider implementations built into Orchard. A type is code, so this set only changes with a
 * new provider; configured instances of a type are separate and dynamic.
 */
public enum ProviderType {
    QEMU_LOCAL("qemu-local"),
    AWS_EC2("aws-ec2"),
    AZURE_VM("azure-vm"),
    GCP_COMPUTE("gcp-compute"),
    CONTAINER("container"),
    KUBERNETES("kubernetes");

    private final String id;

    ProviderType(String id) {
        this.id = id;
    }

    /** The id used as the registry key and in configuration. */
    public String id() {
        return id;
    }

    public static ProviderType fromId(String id) {
        for (ProviderType type : values()) {
            if (type.id.equals(id)) {
                return type;
            }
        }
        String valid = Arrays.stream(values()).map(ProviderType::id).collect(Collectors.joining(", "));
        throw new IllegalArgumentException("Unknown provider type '" + id + "'; valid ids: " + valid);
    }
}
