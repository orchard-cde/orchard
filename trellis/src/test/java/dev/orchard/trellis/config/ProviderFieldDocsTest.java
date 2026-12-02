package dev.orchard.trellis.config;

import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderConfigurations;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

class ProviderFieldDocsTest {

    private static final Path GUIDE = Path.of("..", "docs", "usage", "using-orchard.md");
    private static final Pattern FIRST_COLUMN = Pattern.compile("^\\|\\s*`([^`]+)`\\s*\\|");

    @Test
    void fieldTablesMatchConfigRecords() throws IOException {
        if (!Files.exists(GUIDE)) {
            fail("usage guide not found at " + GUIDE.toAbsolutePath());
        }
        List<String> lines = Files.readAllLines(GUIDE);
        for (ProviderType type : ProviderType.values()) {
            List<String> expected = Arrays.stream(ProviderConfigurations.configClass(type).getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
            assertThat(documentedFields(lines, type.id()))
                .as("documented fields for %s", type.id())
                .isEqualTo(expected);
        }
    }

    private static List<String> documentedFields(List<String> lines, String typeId) {
        int start = lines.indexOf("#### " + typeId);
        assertThat(start).as("heading '#### %s' in the usage guide", typeId).isNotNegative();
        List<String> fields = new ArrayList<>();
        for (int i = start + 1; i < lines.size() && !lines.get(i).startsWith("#"); i++) {
            Matcher m = FIRST_COLUMN.matcher(lines.get(i));
            if (m.find()) {
                fields.add(m.group(1));
            }
        }
        return fields;
    }
}
