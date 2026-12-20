package dev.orchard.core;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RepoUrlsTest {

    @Test
    void stripsUserinfoFromHttps() {
        assertThat(RepoUrls.redact("https://user:ghp_secret@github.com/o/r.git")).isEqualTo("https://github.com/o/r.git");
    }

    @Test
    void stripsTokenOnlyUserinfo() {
        assertThat(RepoUrls.redact("https://x-access-token@github.com/o/r.git")).isEqualTo("https://github.com/o/r.git");
    }

    @Test
    void leavesPlainUrlUnchanged() {
        assertThat(RepoUrls.redact("https://github.com/o/r.git")).isEqualTo("https://github.com/o/r.git");
    }

    @Test
    void leavesScpStyleUnchanged() {
        assertThat(RepoUrls.redact("git@github.com:o/r.git")).isEqualTo("git@github.com:o/r.git");
    }

    @Test
    void nullStaysNull() {
        assertThat(RepoUrls.redact(null)).isNull();
    }

    @Test
    void requirePasswordFreeRejectsPassword() {
        assertThatThrownBy(() -> RepoUrls.requirePasswordFree("https://user:pw@github.com/o/r.git"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GITHUB_TOKEN");
    }

    @Test
    void requirePasswordFreeAcceptsUsernameOnly() {
        assertThatCode(() -> RepoUrls.requirePasswordFree("https://x-access-token@github.com/o/r.git")).doesNotThrowAnyException();
        assertThatCode(() -> RepoUrls.requirePasswordFree("ssh://git@github.com/o/r.git")).doesNotThrowAnyException();
    }

    @Test
    void requirePasswordFreeAcceptsPlainAndScpUrls() {
        assertThatCode(() -> RepoUrls.requirePasswordFree("https://github.com/o/r.git")).doesNotThrowAnyException();
        assertThatCode(() -> RepoUrls.requirePasswordFree("git@github.com:o/r.git")).doesNotThrowAnyException();
    }

    @Test
    void rejectsPasswordWithUppercaseScheme() {
        assertThatThrownBy(() -> RepoUrls.requirePasswordFree("HTTPS://u:pw@github.com/o/r.git"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsPasswordBehindRemoteHelperPrefix() {
        assertThatThrownBy(() -> RepoUrls.requirePasswordFree("https::https://u:pw@github.com/o/r.git"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsUppercaseSchemeWithoutPassword() {
        assertThatCode(() -> RepoUrls.requirePasswordFree("HTTPS://x-access-token@github.com/o/r.git"))
            .doesNotThrowAnyException();
    }

    @Test
    void redactsUppercaseAndRemoteHelperForms() {
        assertThat(RepoUrls.redact("HTTPS://u:pw@github.com/o/r.git")).isEqualTo("HTTPS://github.com/o/r.git");
        assertThat(RepoUrls.redact("https::https://u:pw@github.com/o/r.git")).isEqualTo("https::https://github.com/o/r.git");
    }
}
