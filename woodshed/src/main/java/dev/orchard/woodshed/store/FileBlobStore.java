package dev.orchard.woodshed.store;

import dev.orchard.woodshed.config.WoodshedProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** Blobs at {@code blobs/sha256/<hex>}. Temp files left by an earlier run are removed on construction. */
@Component
public class FileBlobStore implements BlobStore {

    private final Path root;

    @Autowired
    public FileBlobStore(WoodshedProperties properties) throws IOException {
        this(properties.storage().file().basePath());
    }

    public FileBlobStore(Path root) throws IOException {
        this.root = root;
        Path temp = Files.createDirectories(StoreFiles.tempDirectory(root));
        try (var leftovers = Files.newDirectoryStream(temp)) {
            for (Path leftover : leftovers) {
                Files.delete(leftover);
            }
        }
    }

    @Override
    public Optional<Path> find(Digest d) {
        return Optional.of(path(d)).filter(Files::isRegularFile);
    }

    @Override
    public Path newTempFile() throws IOException {
        return StoreFiles.newTempFile(root);
    }

    @Override
    public void commit(Path temp, Digest d) throws IOException {
        StoreFiles.moveIntoPlace(temp, path(d));
    }

    @Override
    public long usableSpace() throws IOException {
        return Files.getFileStore(root).getUsableSpace();
    }

    private Path path(Digest d) {
        return root.resolve("blobs").resolve("sha256").resolve(d.hex());
    }
}
