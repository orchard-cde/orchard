package org.orchard.api.dto;

import java.time.Instant;

/**
 * Whether a container grove's acorn daemon is connected to the gateway, and since when.
 * {@code since} is null while nothing has been reported since trellis started.
 */
public record AcornHealth(boolean connected, Instant since) {}
