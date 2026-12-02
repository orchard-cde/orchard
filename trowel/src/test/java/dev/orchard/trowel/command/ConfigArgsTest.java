package dev.orchard.trowel.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigArgsTest {

  @TempDir Path tmp;

  @Test
  void parse_simplePair() {
    assertThat(ConfigArgs.parse(List.of("a=b"), Map.of())).isEqualTo(Map.of("a", "b"));
  }

  @Test
  void parse_dottedKeyNests() {
    assertThat(ConfigArgs.parse(List.of("m.2=x"), Map.of()))
        .isEqualTo(Map.of("m", Map.of("2", "x")));
  }

  @Test
  void parse_twoDottedKeysMerge() {
    assertThat(ConfigArgs.parse(List.of("m.2=x", "m.4=y"), Map.of()))
        .isEqualTo(Map.of("m", Map.of("2", "x", "4", "y")));
  }

  @Test
  void parse_emptyValue_null() {
    Map<String, Object> expected = new LinkedHashMap<>();
    expected.put("a", null);
    assertThat(ConfigArgs.parse(List.of("a="), Map.of())).isEqualTo(expected);
  }

  @Test
  void parse_overlayKeepsUntouchedBaseKeys() {
    Map<String, Object> base = Map.of("keep", "1", "m", Map.of("2", "x", "4", "y"));
    Map<String, Object> result = ConfigArgs.parse(List.of("m.2=z"), base);
    assertThat(result).isEqualTo(Map.of("keep", "1", "m", Map.of("2", "z", "4", "y")));
    assertThat(base.get("m")).isEqualTo(Map.of("2", "x", "4", "y"));
  }

  @Test
  void parse_overlayReplacesLeaf() {
    assertThat(ConfigArgs.parse(List.of("a=new"), Map.of("a", "old")))
        .isEqualTo(Map.of("a", "new"));
  }

  @Test
  void parse_missingEquals_throws() {
    assertThatThrownBy(() -> ConfigArgs.parse(List.of("oops"), Map.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("expected KEY=VALUE, got 'oops'");
  }

  @Test
  void parse_nestUnderStringLeaf_throws() {
    assertThatThrownBy(() -> ConfigArgs.parse(List.of("a.b=x"), Map.of("a", "leaf")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("'a' is a value, not a map");
  }

  @Test
  void parse_valueMayContainEquals() {
    assertThat(ConfigArgs.parse(List.of("a=b=c"), Map.of())).isEqualTo(Map.of("a", "b=c"));
  }

  @Test
  void readFile_object_ok() throws Exception {
    Path f = tmp.resolve("c.json");
    Files.writeString(f, "{\"a\":\"b\",\"m\":{\"2\":\"x\"},\"n\":null}");
    Map<String, Object> expected = new LinkedHashMap<>();
    expected.put("a", "b");
    expected.put("m", Map.of("2", "x"));
    expected.put("n", null);
    assertThat(ConfigArgs.readFile(f)).isEqualTo(expected);
  }

  @Test
  void readFile_array_throws() throws Exception {
    Path f = tmp.resolve("c.json");
    Files.writeString(f, "[1,2]");
    assertThatThrownBy(() -> ConfigArgs.readFile(f))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(f + " must contain a JSON object");
  }

  @Test
  void toPrettyJson_nestedWithNull_isIndentedAndRoundTrips() throws Exception {
    Map<String, Object> inner = new LinkedHashMap<>();
    inner.put("2", "x");
    inner.put("gone", null);
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("a", "b");
    config.put("m", inner);

    String json = ConfigArgs.toPrettyJson(config);

    assertThat(json).contains("\n").contains("  \"m\"").contains("\"gone\" : null");
    Path f = tmp.resolve("out.json");
    Files.writeString(f, json);
    assertThat(ConfigArgs.readFile(f)).isEqualTo(config);
  }
}
