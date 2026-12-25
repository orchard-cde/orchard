package dev.orchard.woodshed.store;

import java.io.IOException;
import java.util.Optional;

public interface ManifestStore {

    record Manifest(Digest digest, String mediaType, byte[] body) {
    }

    Optional<Manifest> find(Digest d);

    void save(Manifest m) throws IOException;

    Optional<Digest> findTag(String upstream, String repository, String tag);

    void saveTag(String upstream, String repository, String tag, Digest d) throws IOException;
}
