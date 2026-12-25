package dev.orchard.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.List;
import java.util.Map;
import java.util.Set;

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

    /** {@code array}: {@code args} was written as a one-element array. */
    record Sequential(List<String> args, @JsonInclude(JsonInclude.Include.NON_DEFAULT) Boolean array)
            implements LifecycleCommand {

        public Sequential {
            array = Boolean.TRUE.equals(array);
        }

        public Sequential(List<String> args) {
            this(args, false);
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
    }
}
