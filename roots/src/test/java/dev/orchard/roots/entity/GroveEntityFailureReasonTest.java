package dev.orchard.roots.entity;

import dev.orchard.core.model.FailureReason;
import dev.orchard.core.model.Grove;
import dev.orchard.core.model.GroveState;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class GroveEntityFailureReasonTest {
    @Test
    void reasonSurvivesEntityMapping() {
        Grove grove = Grove.plant(UUID.randomUUID(), "n", "https://github.com/o/r.git", "main")
            .withFailureReason(FailureReason.GROVE_CLONE_AUTH_FAILED);
        assertThat(GroveEntity.fromModel(grove).getFailureReason()).isEqualTo("GROVE_CLONE_AUTH_FAILED");
    }

    @Test
    void copyMethodsForwardTheReason() {
        Grove grove = Grove.plant(UUID.randomUUID(), "n", "https://github.com/o/r.git", "main")
            .withFailureReason(FailureReason.GROVE_CLONE_FAILED)
            .withState(GroveState.BLIGHTED);
        assertThat(grove.failureReason()).isEqualTo(FailureReason.GROVE_CLONE_FAILED);
    }
}
