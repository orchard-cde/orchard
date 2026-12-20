package dev.orchard.api.service;

import java.util.List;
import java.util.Locale;

/** Classifies git clone stderr into the grove error code reported to the cultivator. */
public enum CloneFailure {
    AUTH_FAILED("GROVE_CLONE_AUTH_FAILED"),
    OTHER("GROVE_CLONE_FAILED");

    private static final List<String> AUTH_MARKERS =
            List.of("authentication failed", "repository not found", "could not read username");

    private final String code;

    CloneFailure(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static CloneFailure classify(String stderr) {
        if (stderr == null) {
            return OTHER;
        }
        String lower = stderr.toLowerCase(Locale.ROOT);
        return AUTH_MARKERS.stream().anyMatch(lower::contains) ? AUTH_FAILED : OTHER;
    }
}
