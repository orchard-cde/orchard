package dev.orchard.core.model;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class LifecycleCommandTest {

    @Test
    void stringStep_isAShellLineAsWritten() {
        var command = new LifecycleCommand.Sequential(List.of("echo a && echo 'b c'"));

        assertThat(command.shellLines()).containsExactly("echo a && echo 'b c'");
    }

    @Test
    void argv_isQuotedSoTheShellDoesNotResplitIt() {
        var command = new LifecycleCommand.Sequential(List.of("echo", "a b", "$HOME;id", "it's"));

        assertThat(command.shellLines()).containsExactly("'echo' 'a b' '$HOME;id' 'it'\\''s'");
    }

    @Test
    void oneElementArray_isQuoted() {
        var command = new LifecycleCommand.Sequential(List.of("/opt/My Tool/setup"), true);

        assertThat(command.shellLines()).containsExactly("'/opt/My Tool/setup'");
    }

    @Test
    void parallel_givesOneLinePerStepInTheStepsOrder() {
        Map<String, List<String>> steps = new LinkedHashMap<>();
        steps.put("shell", List.of("a; b"));
        steps.put("array", List.of("c d"));
        steps.put("none", List.of());
        steps.put("argv", List.of("e", "f g"));

        var command = new LifecycleCommand.Parallel(steps, Set.of("array"));

        assertThat(command.shellLines()).containsExactly("a; b", "'c d'", "'e' 'f g'");
    }

    @Test
    void emptyCommand_hasNoLines() {
        assertThat(new LifecycleCommand.Sequential(List.of()).shellLines()).isEmpty();
    }

    @Test
    void substitution_appliesToEachArgumentBeforeQuoting() {
        var argv = new LifecycleCommand.Sequential(List.of("ls", "${dir}"));
        var parallel = new LifecycleCommand.Parallel(Map.of("shell", List.of("ls ${dir}")));

        assertThat(argv.shellLines(arg -> arg.replace("${dir}", "a b"))).containsExactly("'ls' 'a b'");
        assertThat(parallel.shellLines(arg -> arg.replace("${dir}", "a b"))).containsExactly("ls a b");
    }
}
