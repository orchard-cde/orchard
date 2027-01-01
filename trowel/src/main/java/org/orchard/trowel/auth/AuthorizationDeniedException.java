package org.orchard.trowel.auth;

public class AuthorizationDeniedException extends FenceAuthException {
    public AuthorizationDeniedException() {
        super("authorization denied");
    }
}
