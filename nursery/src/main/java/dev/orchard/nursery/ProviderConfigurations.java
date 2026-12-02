package dev.orchard.nursery;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.aws.Ec2Config;
import dev.orchard.nursery.azure.AzureConfig;
import dev.orchard.nursery.container.ContainerConfig;
import dev.orchard.nursery.gcp.GoogleComputeConfig;
import dev.orchard.nursery.qemu.QemuConfig;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.stream.Collectors;

/** Binds a nested map of strings to the typed configuration record of a {@link ProviderType}. */
public final class ProviderConfigurations {

    private static final JsonMapper MAPPER = JsonMapper.builder()
        .enable(
            DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
            DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
            DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
        .build();

    private ProviderConfigurations() {
    }

    public static Class<? extends ProviderConfiguration<?>> configClass(ProviderType type) {
        return switch (type) {
            case QEMU_LOCAL -> QemuConfig.class;
            case AWS_EC2 -> Ec2Config.class;
            case AZURE_VM -> AzureConfig.class;
            case GCP_COMPUTE -> GoogleComputeConfig.class;
            case CONTAINER -> ContainerConfig.class;
        };
    }

    public static ProviderConfiguration<?> bind(ProviderType type, Map<String, Object> config) {
        Class<? extends ProviderConfiguration<?>> configClass = configClass(type);
        requireStringLeaves(type, "", config);
        try {
            return MAPPER.convertValue(config, configClass);
        } catch (DatabindException e) {
            throw new ProviderConfigurationException(type.id(), describe(e), e);
        }
    }

    private static String describe(DatabindException e) {
        String path = e.getPath().stream()
            .map(ref -> ref.getPropertyName() != null ? ref.getPropertyName() : "[" + ref.getIndex() + "]")
            .collect(Collectors.joining("."));
        return path.isEmpty() ? e.getOriginalMessage() : "'" + path + "': " + e.getOriginalMessage();
    }

    private static void requireStringLeaves(ProviderType type, String path, Map<?, ?> map) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = path + entry.getKey();
            switch (entry.getValue()) {
                case null -> { }
                case String s -> { }
                case Map<?, ?> nested -> requireStringLeaves(type, key + ".", nested);
                default -> throw new ProviderConfigurationException(type.id(),
                    "'" + key + "' must be a string, but was " + jsonType(entry.getValue()));
            }
        }
    }

    private static String jsonType(Object value) {
        return switch (value) {
            case Number n -> "number";
            case Boolean b -> "boolean";
            case Iterable<?> i -> "array";
            case Object o when o.getClass().isArray() -> "array";
            default -> value.getClass().getSimpleName();
        };
    }
}
