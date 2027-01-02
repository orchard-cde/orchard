package org.orchard.woodshed.store;

import org.orchard.woodshed.config.WoodshedProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Manifest bodies at {@code manifests/sha256/<hex>} with the media type beside them in {@code <hex>.type};
 * tags at {@code tags/<sha256 of upstream, repository and tag>}, so request values never become paths.
 */
@Component
public class FileManifestStore implements ManifestStore, FileStore {

    private final Path root;

    @Autowired
    public FileManifestStore(WoodshedProperties properties) {
        this(properties.storage().file().basePath());
    }

    public FileManifestStore(Path root) {
        this.root = root;
    }

    @Override
    public Path root() {
        return root;
    }

    @Override
    public Optional<Manifest> find(Digest d) {
        return read(mediaTypePath(d)).flatMap(mediaType -> read(bodyPath(d))
                .filter(body -> body.length <= MAX_BYTES && Digest.of(body).equals(d))
                .map(body -> new Manifest(d, new String(mediaType, StandardCharsets.UTF_8), body)));
    }

    @Override
    public void save(Manifest m) throws IOException {
        // The media type goes last: find() treats a manifest without it as absent.
        write(bodyPath(m.digest()), m.body());
        write(mediaTypePath(m.digest()), m.mediaType().getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public Optional<Digest> findTag(String upstream, String repository, String tag) {
        return read(tagPath(upstream, repository, tag))
                .flatMap(content -> Digest.parse(new String(content, StandardCharsets.UTF_8)));
    }

    @Override
    public void saveTag(String upstream, String repository, String tag, Digest d) throws IOException {
        write(tagPath(upstream, repository, tag), d.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Optional<byte[]> read(Path file) {
        try (var in = Files.newInputStream(file)) {
            // One byte over the limit is enough to tell that a file is too large.
            return Optional.of(in.readNBytes(MAX_BYTES + 1));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path bodyPath(Digest d) {
        return root.resolve("manifests").resolve("sha256").resolve(d.hex());
    }

    private Path mediaTypePath(Digest d) {
        return root.resolve("manifests").resolve("sha256").resolve(d.hex() + ".type");
    }

    private Path tagPath(String upstream, String repository, String tag) {
        String key = String.join("\n", upstream, repository, tag);
        return root.resolve("tags").resolve(Digest.of(key.getBytes(StandardCharsets.UTF_8)).hex());
    }
}
