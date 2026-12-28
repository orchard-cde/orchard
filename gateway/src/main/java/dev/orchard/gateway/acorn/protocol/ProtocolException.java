package dev.orchard.gateway.acorn.protocol;

/** A malformed frame or message payload on an acorn connection. */
public final class ProtocolException extends RuntimeException {
    private final String reason;

    public ProtocolException(String reason, String detail) {
        super("acorn protocol: " + reason + ": " + detail);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
