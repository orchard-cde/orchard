package dev.orchard.harvest;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/** Serializes a provider instance's nested string config map to and from the JSON stored on its row. */
public class ProviderConfigSerializer {

    private static final ObjectMapper objectMapper = JsonMapper.builder().build();

    private static final TypeReference<Map<String, Object>> CONFIG_TYPE = new TypeReference<>() {};

    public String serialize(Map<String, Object> config) {
        return objectMapper.writeValueAsString(config);
    }

    public Map<String, Object> deserialize(String json) {
        return objectMapper.readValue(json, CONFIG_TYPE);
    }
}
