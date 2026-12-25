package dev.orchard.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import dev.orchard.core.ShellQuote;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * A devcontainer lifecycle hook. The {@code @type} discriminator lets the sealed
 * hierarchy round-trip through JSON; without it a command serializes as a bare
 * record and fails to deserialize against this abstract type.
 *
 * <p>A step written as a string is one element, a shell line; one written as an array is its elements, an
 * argv. Only a one-element array looks like a string here, so it is marked.
 */
@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "@type")
@JsonSubTypes({
    @JsonSubTypes.Type(value = LifecycleCommand.Sequential.class, name = "sequential"),
    @JsonSubTypes.Type(value = LifecycleCommand.Parallel.class, name = "parallel")
})
public sealed interface LifecycleCommand permits LifecycleCommand.Sequential, LifecycleCommand.Parallel {

    /** This command as shell lines, one per step; those of a parallel command may run at once. */
    default List<String> shellLines() {
        return shellLines(Function.identity());
    }

    /** As {@link #shellLines()}, with {@code substitution} applied to each argument before any quoting. */
    List<String> shellLines(Function<String, String> substitution);

    /** A string is for the shell; an array is an argv, which the shell must not re-split. */
    private static Stream<String> shellLine(List<String> args, boolean array, Function<String, String> substitution) {
        if (args.isEmpty()) {
            return Stream.empty();
        }
        List<String> substituted = args.stream().map(substitution).toList();
        return Stream.of(array || args.size() > 1 ? ShellQuote.join(substituted) : substituted.getFirst());
    }

    /** {@code array}: {@code args} was written as a one-element array. */
    record Sequential(List<String> args, @JsonInclude(JsonInclude.Include.NON_DEFAULT) Boolean array)
            implements LifecycleCommand {

        public Sequential {
            array = Boolean.TRUE.equals(array);
        }

        public Sequential(List<String> args) {
            this(args, false);
        }

        @Override
        public List<String> shellLines(Function<String, String> substitution) {
            return shellLine(args, array, substitution).toList();
        }
    }

    /** {@code arrays} names the steps written as one-element arrays. */
    record Parallel(Map<String, List<String>> steps,
                    @JsonInclude(JsonInclude.Include.NON_EMPTY) Set<String> arrays) implements LifecycleCommand {

        public Parallel {
            arrays = arrays == null ? Set.of() : arrays;
        }

        public Parallel(Map<String, List<String>> steps) {
            this(steps, Set.of());
        }

        @Override
        public List<String> shellLines(Function<String, String> substitution) {
            return steps.entrySet().stream()
                    .flatMap(step -> shellLine(step.getValue(), arrays.contains(step.getKey()), substitution))
                    .toList();
        }
    }
}
