package dev.orchard.woodshed.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/** Temp files and atomic moves shared by the file stores, so a reader never sees a partial file. */
final class StoreFiles {

    private StoreFiles() {
    }

    static Path tempDirectory(Path root) {
        return root.resolve("tmp");
    }

    static Path newTempFile(Path root) throws IOException {
        return Files.createTempFile(Files.createDirectories(tempDirectory(root)), "woodshed-", ".tmp");
    }

    static void moveIntoPlace(Path temp, Path target) throws IOException {
        // Flushed first: otherwise a crash can leave a truncated file under its final name.
        try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        Files.createDirectories(target.getParent());
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
    }

    static void write(Path root, Path target, byte[] content) throws IOException {
        Path temp = newTempFile(root);
        try {
            Files.write(temp, content);
            moveIntoPlace(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
