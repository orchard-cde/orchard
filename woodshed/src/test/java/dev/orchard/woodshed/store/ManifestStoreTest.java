package dev.orchard.woodshed.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ManifestStoreTest {

    private static final String MEDIA_TYPE = "application/vnd.oci.image.index.v1+json";
    private final byte[] body = "{\"schemaVersion\": 2}\n".getBytes(StandardCharsets.UTF_8);
    private final Digest digest = Digest.of(body);
    private final Digest other = new Digest("b".repeat(64));

    @TempDir
    Path storage;

    @Test
    void manifestSurvivesRestartByteForByte() throws Exception {
        new FileManifestStore(storage).save(new ManifestStore.Manifest(digest, MEDIA_TYPE, body));

        var found = new FileManifestStore(storage).find(digest).orElseThrow();

        assertThat(found.digest()).isEqualTo(digest);
        assertThat(found.mediaType()).isEqualTo(MEDIA_TYPE);
        assertThat(found.body()).isEqualTo(body);
    }

    @Test
    void manifestWithoutItsMediaTypeRecordIsAbsent() throws Exception {
        new FileManifestStore(storage).save(new ManifestStore.Manifest(digest, MEDIA_TYPE, body));
        Files.delete(storage.resolve("manifests/sha256/" + digest.hex() + ".type"));

        assertThat(new FileManifestStore(storage).find(digest)).isEmpty();
    }

    @Test
    void manifestOverTheSizeLimitIsAbsent() throws Exception {
        byte[] huge = new byte[ManifestStore.MAX_BYTES + 1];
        ManifestStore store = new FileManifestStore(storage);
        store.save(new ManifestStore.Manifest(Digest.of(huge), MEDIA_TYPE, huge));

        assertThat(store.find(Digest.of(huge))).isEmpty();
    }

    @Test
    void tagSurvivesRestartAndFollowsTheLastSave() throws Exception {
        ManifestStore store = new FileManifestStore(storage);
        store.saveTag("docker.io", "library/alpine", "3", other);
        store.saveTag("docker.io", "library/alpine", "3", digest);

        ManifestStore reopened = new FileManifestStore(storage);

        assertThat(reopened.findTag("docker.io", "library/alpine", "3")).contains(digest);
        assertThat(reopened.findTag("ghcr.io", "library/alpine", "3")).isEmpty();
        assertThat(reopened.findTag("docker.io", "library/alpine", "4")).isEmpty();
    }

    @Test
    void tagNamesCannotEscapeTheStorageDirectory() throws Exception {
        Path root = storage.resolve("root");
        ManifestStore store = new FileManifestStore(root);

        store.saveTag("docker.io", "../../../escaped", "3", digest);

        assertThat(store.findTag("docker.io", "../../../escaped", "3")).contains(digest);
        try (var entries = Files.list(storage)) {
            assertThat(entries).containsExactly(root);
        }
    }
}
