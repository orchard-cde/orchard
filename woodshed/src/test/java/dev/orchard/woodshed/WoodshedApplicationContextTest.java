package dev.orchard.woodshed;

import dev.orchard.woodshed.store.BlobStore;
import dev.orchard.woodshed.store.ManifestStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class WoodshedApplicationContextTest {

    @TempDir
    static Path storage;

    @DynamicPropertySource
    static void storagePath(DynamicPropertyRegistry registry) {
        registry.add("orchard.woodshed.storage.file.base-path", storage::toString);
    }

    @Autowired
    private BlobStore blobStore;

    @Autowired
    private ManifestStore manifestStore;

    @Test
    void contextLoadsWithStoresUnderTheConfiguredPath() throws Exception {
        assertThat(blobStore.newTempFile()).startsWith(storage);
        assertThat(manifestStore).isNotNull();
    }
}
