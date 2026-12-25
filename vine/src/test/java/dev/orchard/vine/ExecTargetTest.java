package dev.orchard.vine;

import dev.orchard.core.model.ContainerRuntime;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ExecTargetTest {

    private static ExecTarget target(ContainerRuntime runtime) {
        return new ExecTarget(null, "/ws", UUID.randomUUID(), runtime);
    }

    @Test
    void withARuntime_execsIntoTheContainer() {
        assertThat(target(ContainerRuntime.PODMAN).containerExec("abc").shell("id").argv())
            .containsExactly("podman", "exec", "abc", "/bin/sh", "-c", "id");
    }

    @Test
    void withoutARuntime_entersThePod() {
        assertThat(target(null).containerExec("grove-1").shell("id").argv())
            .containsExactly("/.orchard/enter", "/bin/sh", "-c", "id");
    }
}
