package dev.orchard.nursery;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.aws.Ec2Config;
import dev.orchard.nursery.azure.AzureConfig;
import dev.orchard.nursery.container.ContainerConfig;
import dev.orchard.nursery.gcp.GoogleComputeConfig;
import dev.orchard.nursery.qemu.QemuConfig;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.ToStringSerializer;

import java.nio.file.Path;
import java.util.LinkedHashMap;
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

    private static final JsonMapper TO_CONFIG_MAPPER = JsonMapper.builder()
        .addModule(new SimpleModule().addSerializer(Path.class, ToStringSerializer.instance))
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

    /** The inverse of {@link #bind}: the nested string map that binds back to an equal record. */
    public static Map<String, Object> toConfig(ProviderConfiguration<?> record) {
        Map<String, Object> raw = TO_CONFIG_MAPPER.convertValue(record, new TypeReference<Map<String, Object>>() { });
        return stringLeaves(raw);
    }

    private static Map<String, Object> stringLeaves(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> result.put(String.valueOf(key), switch (value) {
            case null -> null;
            case Map<?, ?> nested -> stringLeaves(nested);
            default -> String.valueOf(value);
        }));
        return result;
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
                case String _ -> { }
                case Map<?, ?> nested -> requireStringLeaves(type, key + ".", nested);
                default -> throw new ProviderConfigurationException(type.id(),
                    "'" + key + "' must be a string, but was " + jsonType(entry.getValue()));
            }
        }
    }

    private static String jsonType(Object value) {
        return switch (value) {
            case Number _ -> "number";
            case Boolean _ -> "boolean";
            case Iterable<?> _ -> "array";
            case Object[] _ -> "array";
            default -> value.getClass().getSimpleName();
        };
    }
}
