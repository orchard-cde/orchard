package dev.orchard.core.model;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class LifecycleCommandTest {

    @Test
    void shellLines_keepsAStringStepAndJoinsAnArrayWithSpaces() {
        assertThat(new LifecycleCommand.Sequential(List.of("echo a && echo 'b c'")).shellLines())
            .containsExactly("echo a && echo 'b c'");
        assertThat(new LifecycleCommand.Sequential(List.of("echo", "$HOME")).shellLines())
            .containsExactly("echo $HOME");
        assertThat(new LifecycleCommand.Sequential(List.of("a b"), true).shellLines())
            .containsExactly("a b");
    }

    @Test
    void theCallerRendersStringsAndArraysApart_oneLinePerStepInTheStepsOrder() {
        Map<String, List<String>> steps = new LinkedHashMap<>();
        steps.put("string", List.of("a; b"));
        steps.put("array", List.of("c d"));
        steps.put("none", List.of());
        steps.put("argv", List.of("e", "f g"));

        var command = new LifecycleCommand.Parallel(steps, Set.of("array"));

        assertThat(command.shellLines(line -> "string " + line, args -> "argv " + args))
            .containsExactly("string a; b", "argv [c d]", "argv [e, f g]");
    }

    @Test
    void emptyCommand_hasNoLines() {
        assertThat(new LifecycleCommand.Sequential(List.of()).shellLines()).isEmpty();
    }
}
