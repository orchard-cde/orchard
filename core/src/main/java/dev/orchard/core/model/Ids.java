package dev.orchard.core.model;

import java.util.Optional;
import java.util.UUID;

public final class Ids {

    private Ids() {
    }

    /** Parses a UUID only when the text is its canonical form; the lenient forms {@link UUID#fromString} accepts are rejected. */
    public static Optional<UUID> canonicalUuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            return id.toString().equalsIgnoreCase(value) ? Optional.of(id) : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
