package dev.orchard.harvest;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderConfigSerializerTest {

    private final ProviderConfigSerializer serializer = new ProviderConfigSerializer();

    @Test
    void roundTrip_nestedMapWithNullLeaf() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("a", "1");
        config.put("m", new LinkedHashMap<>(Map.of("2", "x")));
        config.put("n", null);

        Map<String, Object> result = serializer.deserialize(serializer.serialize(config));

        assertThat(result).isEqualTo(config);
        assertThat(result).containsKey("n");
        assertThat(result.get("n")).isNull();
    }

    @Test
    void deserialize_object_returnsLinkedHashMapOrder() {
        Map<String, Object> result = serializer.deserialize("{\"z\":\"1\",\"a\":\"2\",\"m\":\"3\"}");

        assertThat(List.copyOf(result.keySet())).containsExactly("z", "a", "m");
    }

    @Test
    void deserialize_notAnObject_throws() {
        assertThatThrownBy(() -> serializer.deserialize("[]")).isInstanceOf(RuntimeException.class);
    }
}
