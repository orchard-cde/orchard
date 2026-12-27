package dev.orchard.nursery;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.aws.Ec2Config;
import dev.orchard.nursery.azure.AzureConfig;
import dev.orchard.nursery.container.ContainerConfig;
import dev.orchard.nursery.gcp.GoogleComputeConfig;
import dev.orchard.nursery.kubernetes.KubernetesConfig;
import dev.orchard.nursery.qemu.QemuConfig;
import tools.jackson.core.JsonParser;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.deser.std.StdScalarDeserializer;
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
        .addModule(new SimpleModule()
            .addSerializer(Path.class, ToStringSerializer.instance)
            .addDeserializer(Path.class, new StdScalarDeserializer<Path>(Path.class) {
                @Override
                public Path deserialize(JsonParser parser, DeserializationContext context) {
                    String value = parser.getString();
                    String home = System.getProperty("user.home");
                    if (value.equals("~")) {
                        return Path.of(home);
                    }
                    return Path.of(value.startsWith("~/") ? home + value.substring(1) : value);
                }
            }))
        .build();

    /** For Kubernetes, whose record defaults or rejects an absent value itself. */
    private static final JsonMapper OPTIONAL_KEYS_MAPPER = MAPPER.rebuild()
        .disable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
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
            case KUBERNETES -> KubernetesConfig.class;
        };
    }

    public static ProviderConfiguration<?> bind(ProviderType type, Map<String, Object> config) {
        Class<? extends ProviderConfiguration<?>> configClass = configClass(type);
        requireStringLeaves(type, "", config);
        Map<String, Object> complete = new LinkedHashMap<>(config);
        if (type == ProviderType.QEMU_LOCAL || type == ProviderType.AWS_EC2) {
            // Rows stored before these settings existed lack the keys; absent means unset.
            complete.putIfAbsent("woodshedUrl", null);
            complete.putIfAbsent("woodshedRegistries", null);
        }
        try {
            JsonMapper mapper = type == ProviderType.KUBERNETES ? OPTIONAL_KEYS_MAPPER : MAPPER;
            return mapper.convertValue(complete, configClass);
        } catch (DatabindException e) {
            String path = e.getPath().stream()
                .map(ref -> ref.getPropertyName() != null ? ref.getPropertyName() : "[" + ref.getIndex() + "]")
                .collect(Collectors.joining("."));
            throw new ProviderConfigurationException(type.id(),
                path.isEmpty() ? e.getOriginalMessage() : "'" + path + "': " + e.getOriginalMessage(), e);
        }
    }

    /** The inverse of {@link #bind}: the nested string map that binds back to an equal record. */
    public static Map<String, Object> toConfig(ProviderConfiguration<?> record) {
        Map<String, Object> raw = MAPPER.convertValue(record, new TypeReference<Map<String, Object>>() { });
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

    private static void requireStringLeaves(ProviderType type, String path, Map<?, ?> map) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = path + entry.getKey();
            switch (entry.getValue()) {
                case null -> { }
                case String _ -> { }
                case Map<?, ?> nested -> requireStringLeaves(type, key + ".", nested);
                case Object value -> throw new ProviderConfigurationException(type.id(),
                    "'" + key + "' must be a string, but was " + switch (value) {
                        case Number _ -> "number";
                        case Boolean _ -> "boolean";
                        case Iterable<?> _, Object[] _ -> "array";
                        default -> value.getClass().getSimpleName();
                    });
            }
        }
    }
}
