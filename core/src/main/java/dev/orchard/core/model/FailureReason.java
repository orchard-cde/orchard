package dev.orchard.core.model;

import java.util.List;
import java.util.Locale;

/**
 * Why a grove went {@code BLIGHTED} during provisioning. Constant names are the codes shown to
 * cultivators, so the JSON and CLI output carry the same strings as before.
 */
public enum FailureReason {
    GROVE_CLONE_AUTH_FAILED,
    GROVE_CLONE_FAILED,
    GROVE_CLONE_TOKEN_INVALID;

    private static final List<String> AUTH_MARKERS =
            List.of("authentication failed", "repository not found", "could not read username");

    /** Classifies git clone stderr: auth-shaped messages are {@link #GROVE_CLONE_AUTH_FAILED}, anything else is {@link #GROVE_CLONE_FAILED}. */
    public static FailureReason fromCloneStderr(String stderr) {
        if (stderr == null) {
            return GROVE_CLONE_FAILED;
        }
        String lower = stderr.toLowerCase(Locale.ROOT);
        return AUTH_MARKERS.stream().anyMatch(lower::contains) ? GROVE_CLONE_AUTH_FAILED : GROVE_CLONE_FAILED;
    }
}
