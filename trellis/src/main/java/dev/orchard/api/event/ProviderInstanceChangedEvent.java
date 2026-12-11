package dev.orchard.api.event;

import java.util.UUID;

/** Published after a committed update to a provider instance's configuration. */
public record ProviderInstanceChanged(UUID instanceId) {
}
