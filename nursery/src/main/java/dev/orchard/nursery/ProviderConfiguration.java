package dev.orchard.nursery;

import java.util.Map;

/**
 * Marker for the typed configuration record of a {@link GroveProvider}.
 *
 * @param <P> the provider this configuration belongs to
 */
public interface ProviderConfiguration<P extends GroveProvider> {

    /** Fields that cannot change while the instance owns groves, since the groves live where they point. */
    default Map<String, Object> relocatingFields() {
        return Map.of();
    }
}
