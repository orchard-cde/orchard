package org.orchard.fence.acorn;

import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

/** Issues, revokes and verifies 256-bit per-grove acorn secrets. */
@Service
public final class AgentSecretService {
    public static final int SECRET_BYTES = 32;

    private final AgentSecretStore store;
    private final SecureRandom random = new SecureRandom();

    public AgentSecretService(AgentSecretStore store) {
        this.store = store;
    }

    /** Generates a new secret, replacing any previous one for the grove. */
    public String issue(UUID groveId) {
        byte[] secret = new byte[SECRET_BYTES];
        random.nextBytes(secret);
        store.put(groveId, sha256(secret));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    public void revoke(UUID groveId) {
        store.delete(groveId);
    }

    public boolean verify(UUID groveId, String secret) {
        if (secret == null || secret.isBlank()) {
            return false;
        }
        byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(secret);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (decoded.length != SECRET_BYTES) {
            return false;
        }
        return store.get(groveId)
                .map(hash -> MessageDigest.isEqual(hash, sha256(decoded)))
                .orElse(false);
    }

    private static byte[] sha256(byte[] secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
