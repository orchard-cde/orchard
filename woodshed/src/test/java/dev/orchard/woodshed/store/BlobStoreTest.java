package dev.orchard.woodshed.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class BlobStoreTest {

    private static final String HEX = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";
    private final Digest digest = new Digest(HEX);

    @TempDir
    Path storage;

    @Test
    void blobIsVisibleOnlyAfterCommit() throws Exception {
        BlobStore store = new FileBlobStore(storage);
        Path temp = store.newTempFile();
        Files.writeString(temp, "hello");
        assertThat(store.find(digest)).isEmpty();

        store.commit(temp, digest);

        assertThat(store.find(digest)).isPresent();
        assertThat(store.find(digest).orElseThrow()).hasContent("hello");
        assertThat(temp).doesNotExist();
    }

    @Test
    void committedBlobsSurviveRestartAndLeftoverTempFilesDoNot() throws Exception {
        BlobStore store = new FileBlobStore(storage);
        Path temp = store.newTempFile();
        Files.writeString(temp, "hello");
        store.commit(temp, digest);
        Path leftoverTemp = store.newTempFile();

        BlobStore reopened = new FileBlobStore(storage);

        assertThat(reopened.find(digest)).isPresent();
        assertThat(leftoverTemp).doesNotExist();
    }

    @Test
    void reportsUsableSpace() throws Exception {
        assertThat(new FileBlobStore(storage).usableSpace()).isPositive();
    }

    @Test
    void parsesOnlyLowercaseSha256Digests() {
        assertThat(Digest.parse("sha256:" + HEX)).contains(digest);
        assertThat(digest).hasToString("sha256:" + HEX);
        assertThat(Digest.parse(null)).isEmpty();
        assertThat(Digest.parse(HEX)).isEmpty();
        assertThat(Digest.parse("sha512:" + HEX)).isEmpty();
        assertThat(Digest.parse("sha256:" + HEX.toUpperCase())).isEmpty();
        assertThat(Digest.parse("sha256:" + HEX.substring(1))).isEmpty();
        assertThat(Digest.parse("sha256:" + HEX + "0")).isEmpty();
        assertThat(Digest.parse("sha256:../../" + HEX.substring(6))).isEmpty();
    }
}
