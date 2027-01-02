package org.orchard.fence.acorn;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class FileAgentSecretStoreTest {
    @Test
    void putGetDeleteAndSurvivesNewStoreInstance(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("nested/acorn-secrets");
        UUID grove = UUID.randomUUID();
        byte[] hash = new byte[32];
        for (int i = 0; i < hash.length; i++) {
            hash[i] = (byte) (i + 1);
        }
        String plaintext = "do-not-write-this-plaintext";

        FileAgentSecretStore store = new FileAgentSecretStore(file.toString());
        assertThat(store.get(grove)).isEmpty();
        store.put(grove, hash);
        assertThat(store.get(grove)).contains(hash);

        String contents = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(contents).contains(Base64.getUrlEncoder().withoutPadding().encodeToString(hash));
        assertThat(contents).doesNotContain(plaintext);
        assertThat(Files.getPosixFilePermissions(file))
                .isEqualTo(PosixFilePermissions.fromString("rw-------"));

        // A fresh store instance on the same file sees the stored hash.
        assertThat(new FileAgentSecretStore(file.toString()).get(grove)).contains(hash);

        store.delete(grove);
        assertThat(store.get(grove)).isEmpty();
        assertThat(new FileAgentSecretStore(file.toString()).get(grove)).isEmpty();
    }
}
