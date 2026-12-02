package dev.orchard.trowel.command;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class ConfigArgs {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();
  private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

  private ConfigArgs() {}

  static Map<String, Object> parse(List<String> pairs, Map<String, Object> base) {
    Map<String, Object> result = deepCopy(Objects.requireNonNull(base, "base"));
    for (String pair : pairs) {
      int eq = pair.indexOf('=');
      if (eq < 0) {
        throw new IllegalArgumentException("expected KEY=VALUE, got '" + pair + "'");
      }
      String[] path = pair.substring(0, eq).split("\\.");
      String value = pair.substring(eq + 1);
      Map<String, Object> current = result;
      for (int i = 0; i < path.length - 1; i++) {
        Object child = current.get(path[i]);
        if (child == null) {
          Map<String, Object> created = new LinkedHashMap<>();
          current.put(path[i], created);
          current = created;
        } else if (child instanceof Map<?, ?>) {
          @SuppressWarnings("unchecked")
          Map<String, Object> nested = (Map<String, Object>) child;
          current = nested;
        } else {
          throw new IllegalArgumentException(
              "'" + String.join(".", Arrays.copyOfRange(path, 0, i + 1)) + "' is a value, not a map");
        }
      }
      current.put(path[path.length - 1], value.isEmpty() ? null : value);
    }
    return result;
  }

  static Map<String, Object> readFile(Path jsonFile) {
    try {
      JsonNode node = MAPPER.readTree(Files.readString(jsonFile));
      if (!node.isObject()) {
        throw new IllegalArgumentException(jsonFile + " must contain a JSON object");
      }
      return MAPPER.convertValue(node, MAP_TYPE);
    } catch (IOException | JacksonException e) {
      throw new IllegalArgumentException(e.getMessage(), e);
    }
  }

  static String toPrettyJson(Map<String, Object> config) {
    return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(config);
  }

  private static Map<String, Object> deepCopy(Map<String, Object> source) {
    Map<String, Object> copy = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : source.entrySet()) {
      Object v = e.getValue();
      if (v instanceof Map<?, ?>) {
        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) v;
        copy.put(e.getKey(), deepCopy(nested));
      } else {
        copy.put(e.getKey(), v);
      }
    }
    return copy;
  }
}
