package dev.orchard.woodshed.store;

import java.io.IOException;
import java.util.Optional;

public interface ManifestStore {

    /** The usual registry limit on a manifest, which bounds what one can take from the heap. */
    int MAX_BYTES = 4 * 1024 * 1024;

    record Manifest(Digest digest, String mediaType, byte[] body) {
    }

    /** Empty if absent, or if the stored body no longer matches {@code d}. */
    Optional<Manifest> find(Digest d);

    void save(Manifest m) throws IOException;

    Optional<Digest> findTag(String upstream, String repository, String tag);

    void saveTag(String upstream, String repository, String tag, Digest d) throws IOException;
}
