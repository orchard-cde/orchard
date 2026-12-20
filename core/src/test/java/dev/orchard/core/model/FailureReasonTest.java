package dev.orchard.core.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FailureReasonTest {
    @ParameterizedTest
    @ValueSource(strings = {
        "fatal: Authentication failed for 'https://github.com/o/r.git/'",
        "remote: Repository not found.\nfatal: repository 'https://github.com/o/r.git/' not found",
        "fatal: could not read Username for 'https://github.com': terminal prompts disabled"})
    void authMessagesClassifyAsAuthFailed(String stderr) {
        assertThat(FailureReason.fromCloneStderr(stderr)).isEqualTo(FailureReason.GROVE_CLONE_AUTH_FAILED);
    }

    @Test
    void networkFailureIsCloneFailed() {
        assertThat(FailureReason.fromCloneStderr(
            "fatal: unable to access 'https://github.com/o/r.git/': Could not resolve host"))
            .isEqualTo(FailureReason.GROVE_CLONE_FAILED);
    }

    @Test
    void nullIsCloneFailed() {
        assertThat(FailureReason.fromCloneStderr(null)).isEqualTo(FailureReason.GROVE_CLONE_FAILED);
    }

    @Test
    void wireNamesAreUnchanged() {
        assertThat(FailureReason.valueOf("GROVE_CLONE_TOKEN_INVALID").name()).isEqualTo("GROVE_CLONE_TOKEN_INVALID");
    }
}
