package org.orchard.woodshed.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * The file-backed stores' shared rule: content is written to a temp file under the root and moved into its final
 * name, so a reader never sees a partial file.
 */
interface FileStore {

    /** The directory every file of the store lives under. */
    Path root();

    default Path tempDirectory() {
        return root().resolve("tmp");
    }

    default Path tempFile() throws IOException {
        return Files.createTempFile(Files.createDirectories(tempDirectory()), "woodshed-", ".tmp");
    }

    default void moveIntoPlace(Path temp, Path target) throws IOException {
        // Flushed first: otherwise a crash can leave a truncated file under its final name.
        try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        Files.createDirectories(target.getParent());
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
    }

    default void write(Path target, byte[] content) throws IOException {
        Path temp = tempFile();
        try {
            Files.write(temp, content);
            moveIntoPlace(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
