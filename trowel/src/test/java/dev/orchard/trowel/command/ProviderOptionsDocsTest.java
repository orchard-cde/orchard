package dev.orchard.trowel.command;

import dev.orchard.core.model.ProviderType;
import dev.orchard.trowel.Trowel;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import picocli.CommandLine.Model.OptionSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

class ProviderOptionsDocsTest {

    private static final Path GUIDE = Path.of("..", "docs", "usage", "using-orchard.md");
    private static final Pattern FIRST_COLUMN = Pattern.compile("^\\|\\s*`([^`]+)`\\s*\\|");

    @Test
    void typeOptionsMatchDocumentedFields() throws IOException {
        if (!Files.exists(GUIDE)) {
            fail("usage guide not found at " + GUIDE.toAbsolutePath());
        }
        List<String> lines = Files.readAllLines(GUIDE);
        CommandLine provider = new CommandLine(new Trowel()).getSubcommands().get("provider");
        for (String verb : new String[] {"add", "edit"}) {
            Map<String, CommandLine> types = provider.getSubcommands().get(verb).getSubcommands();
            assertThat(types.keySet()).as("%s subcommands", verb)
                .isEqualTo(Arrays.stream(ProviderType.values()).map(ProviderType::id).collect(Collectors.toSet()));
            for (Map.Entry<String, CommandLine> type : types.entrySet()) {
                assertThat(optionFields(type.getValue()))
                    .as("%s %s options", verb, type.getKey())
                    .isEqualTo(documentedFields(lines, type.getKey()));
            }
        }
    }

    private static Set<String> optionFields(CommandLine typeCommand) {
        return typeCommand.getCommandSpec().mixins().get("options").options().stream()
            .map(OptionSpec::longestName)
            .map(name -> name.equals("--machine-type") ? "machineTypeMapping" : camel(name.substring(2)))
            .collect(Collectors.toSet());
    }

    private static String camel(String kebab) {
        Matcher m = Pattern.compile("-([a-z])").matcher(kebab);
        return m.replaceAll(r -> r.group(1).toUpperCase());
    }

    private static Set<String> documentedFields(List<String> lines, String typeId) {
        int start = lines.indexOf("#### " + typeId);
        assertThat(start).as("heading '#### %s' in the usage guide", typeId).isNotNegative();
        Set<String> fields = new HashSet<>();
        for (int i = start + 1; i < lines.size() && !lines.get(i).startsWith("#"); i++) {
            Matcher m = FIRST_COLUMN.matcher(lines.get(i));
            if (m.find()) {
                fields.add(m.group(1));
            }
        }
        return fields;
    }
}
