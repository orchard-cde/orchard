package dev.orchard.vine;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KubernetesRetrySettingsTest {

    private static final Duration SECOND = Duration.ofSeconds(1);

    @Test
    void noRetriesIsAllowed() {
        assertThatCode(() -> new KubernetesRetry(0, SECOND, SECOND)).doesNotThrowAnyException();
    }

    @Test
    void settingsThatCannotBeFollowedAreRefused() {
        assertThatThrownBy(() -> new KubernetesRetry(-1, SECOND, SECOND)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new KubernetesRetry(1, Duration.ZERO, SECOND))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new KubernetesRetry(1, SECOND, Duration.ZERO))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
