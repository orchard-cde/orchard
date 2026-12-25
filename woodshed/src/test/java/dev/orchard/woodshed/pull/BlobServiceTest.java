package dev.orchard.woodshed.pull;

import dev.orchard.woodshed.FakeRegistry;
import dev.orchard.woodshed.FakeRegistry.Reply;
import dev.orchard.woodshed.config.WoodshedProperties;
import dev.orchard.woodshed.store.Digest;
import dev.orchard.woodshed.store.FileBlobStore;
import dev.orchard.woodshed.upstream.UpstreamClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BlobServiceTest {

    @Test
    @Timeout(20)
    void downloadThreadThatCannotStart_doesNotStrandLaterRequests(@TempDir Path storage) throws Exception {
        byte[] bytes = "a blob".getBytes(StandardCharsets.UTF_8);
        Digest digest = Digest.of(bytes);
        try (FakeRegistry registry = FakeRegistry.start()) {
            registry.stub("/v2/library/a/blobs/" + digest, Reply.ok(bytes));
            var properties = new WoodshedProperties(storage,
                    Map.of("docker.io", new WoodshedProperties.Upstream(registry.url())),
                    Duration.ofSeconds(5), Duration.ofSeconds(5));
            AtomicBoolean failing = new AtomicBoolean(true);
            try (UpstreamClient client = new UpstreamClient(properties)) {
                BlobService blobs = new BlobService(client, new FileBlobStore(storage),
                        new ServedBytes(new SimpleMeterRegistry()), Clock.systemUTC(), task -> {
                            if (failing.get()) {
                                throw new OutOfMemoryError("unable to create native thread");
                            }
                            Thread.ofVirtual().start(task);
                        });
                assertThatThrownBy(() -> blobs.open("docker.io", "library/a", digest, false, null))
                        .isInstanceOf(OutOfMemoryError.class);

                failing.set(false);
                try (var content = (BlobService.Result.Content) blobs.open(
                        "docker.io", "library/a", digest, false, null)) {
                    ByteArrayOutputStream received = new ByteArrayOutputStream();
                    content.body().writeTo(received);
                    assertThat(received.toByteArray()).isEqualTo(bytes);
                }
            }
        }
    }
}
