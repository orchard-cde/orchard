package dev.orchard.woodshed.store;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

public interface BlobStore {

    Optional<Path> find(Digest d);

    /** An empty file on the same file system as the store, to be filled and then committed. */
    Path newTempFile() throws IOException;

    /** Moves {@code temp} into the store. The caller has already checked that its content matches {@code d}. */
    void commit(Path temp, Digest d) throws IOException;

    long usableSpace() throws IOException;
}
