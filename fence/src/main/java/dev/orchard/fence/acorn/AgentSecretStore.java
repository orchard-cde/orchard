package dev.orchard.fence.acorn;

import java.util.Optional;
import java.util.UUID;

/** Stores SHA-256 hashes of per-grove acorn secrets; never stores plaintext. */
public interface AgentSecretStore {
    void put(UUID groveId, byte[] sha256);

    Optional<byte[]> get(UUID groveId);

    void delete(UUID groveId);
}
