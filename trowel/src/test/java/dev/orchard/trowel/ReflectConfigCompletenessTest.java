package dev.orchard.trowel;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class ReflectConfigCompletenessTest {

    private static final String RESOURCE =
        "META-INF/native-image/dev.orchard/trowel-jackson/reflect-config.json";

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ReflectEntry(String name) {}

    /** Scans the whole module: every record here is bound by Jackson, wherever it is declared. */
    @Test
    void everyTrowelRecordIsListed() throws Exception {
        Set<String> listed;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(RESOURCE)) {
            assertThat(in).as(RESOURCE).isNotNull();
            listed = Arrays.stream(JsonMapper.builder().build().readValue(in, ReflectEntry[].class))
                .map(ReflectEntry::name)
                .collect(Collectors.toSet());
        }

        Path classes = Path.of(Trowel.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> records = new ArrayList<>();
        try (Stream<Path> files = Files.walk(classes)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                String name = classes.relativize(file).toString()
                    .replace(file.getFileSystem().getSeparator(), ".")
                    .replaceAll("\\.class$", "");
                if (Class.forName(name, false, getClass().getClassLoader()).isRecord()) {
                    records.add(name);
                }
            }
        }

        assertThat(records).isNotEmpty();
        assertThat(listed).containsAll(records);
    }

    @Test
    void everyListedNameResolves() throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(RESOURCE)) {
            assertThat(in).as(RESOURCE).isNotNull();
            for (ReflectEntry entry : JsonMapper.builder().build().readValue(in, ReflectEntry[].class)) {
                assertThat(Class.forName(entry.name())).as(entry.name()).isNotNull();
            }
        }
    }
}
