package org.orchard.woodshed.pull;

import org.orchard.woodshed.FakeRegistry;
import org.orchard.woodshed.FakeRegistry.Reply;
import org.orchard.woodshed.SteppingTime;
import org.orchard.woodshed.config.WoodshedProperties;
import org.orchard.woodshed.store.Digest;
import org.orchard.woodshed.store.FileManifestStore;
import org.orchard.woodshed.upstream.UpstreamClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.util.unit.DataSize;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ManifestServiceTest {

    @Test
    @Timeout(60)
    void trickledManifest_givesUpAfterAMinute_as502(@TempDir Path storage) throws Exception {
        byte[] body = "{\"schemaVersion\":2,\"trickled\":true}".getBytes(StandardCharsets.UTF_8);
        try (FakeRegistry registry = FakeRegistry.start()) {
            registry.stub("/v2/library/trickle/manifests/latest", Reply.ok(body)
                    .withHeader("Content-Type", "application/vnd.oci.image.manifest.v1+json")
                    .withHeader("Docker-Content-Digest", Digest.of(body).toString())
                    .trickled(Duration.ofMillis(20)));
            var properties = new WoodshedProperties(null,
                    Map.of("docker.io", new WoodshedProperties.Upstream(registry.url())),
                    Duration.ofSeconds(5), Duration.ofSeconds(5), 256,
                    Duration.ofSeconds(60), Duration.ofHours(24), DataSize.ofMegabytes(1),
                    DataSize.ofGigabytes(1), Duration.ofSeconds(60), 1024, Duration.ofHours(1), DataSize.ofKilobytes(64), DataSize.ofKilobytes(64), DataSize.ofKilobytes(64));
            try (UpstreamClient upstreams = new UpstreamClient(properties)) {
                var manifests = new ManifestService(upstreams, new FileManifestStore(storage));

                // Each reading of the time is 31 s later than the last: each gap is allowed, the rate is not.
                try (var time = SteppingTime.step(Duration.ofSeconds(31))) {
                    var result = manifests.resolve("docker.io", "library/trickle", "latest", null);

                    assertThat(result).isInstanceOfSatisfying(ManifestService.Result.Failed.class,
                            failed -> assertThat(failed.status()).isEqualTo(HttpStatus.BAD_GATEWAY.value()));
                }
            }
        }
    }
}
