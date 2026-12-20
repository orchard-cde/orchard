package dev.orchard.api.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CloneFailureTest {
    @ParameterizedTest
    @ValueSource(strings = {
        "fatal: Authentication failed for 'https://github.com/o/r.git/'",
        "remote: Repository not found.\nfatal: repository 'https://github.com/o/r.git/' not found",
        "fatal: could not read Username for 'https://github.com': terminal prompts disabled"})
    void authMessagesClassifyAsAuthFailed(String stderr) {
        assertThat(CloneFailure.classify(stderr)).isEqualTo(CloneFailure.AUTH_FAILED);
    }

    @Test
    void networkFailureIsOther() {
        assertThat(CloneFailure.classify("fatal: unable to access 'https://github.com/o/r.git/': Could not resolve host"))
            .isEqualTo(CloneFailure.OTHER);
    }

    @Test
    void nullIsOther() {
        assertThat(CloneFailure.classify(null)).isEqualTo(CloneFailure.OTHER);
    }

    @Test
    void codesAreExact() {
        assertThat(CloneFailure.AUTH_FAILED.code()).isEqualTo("GROVE_CLONE_AUTH_FAILED");
        assertThat(CloneFailure.OTHER.code()).isEqualTo("GROVE_CLONE_FAILED");
    }
}
