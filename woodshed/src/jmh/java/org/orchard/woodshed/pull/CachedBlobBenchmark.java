package org.orchard.woodshed.pull;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.orchard.woodshed.config.WoodshedProperties;
import org.orchard.woodshed.store.Digest;
import org.orchard.woodshed.store.FileBlobStore;
import org.orchard.woodshed.support.BenchFiles;
import org.orchard.woodshed.support.BenchProperties;
import org.orchard.woodshed.support.BenchRegistry;
import org.orchard.woodshed.support.ByteCounter;
import org.orchard.woodshed.upstream.UpstreamClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * A stored blob whose digest has already been checked once, from the page cache. A whole response is hashed
 * again as it is sent; a ranged one is not, and {@code holdBack} plays no part in it.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class CachedBlobBenchmark {

    private static final String REPOSITORY = "library/repository";
    private static final int RANGE_START = 1024;

    @Param({"4096", "1048576", "104857600"})
    public int size;

    @Param({"16KB", "64KB", "256KB"})
    public String chunkSize;

    @Param({"1KB", "64KB", "1MB"})
    public String holdBack;

    private Path directory;
    private BenchRegistry registry;
    private UpstreamClient client;
    private BlobService service;
    private Digest digest;

    @Setup
    public void setUp() throws IOException, InterruptedException {
        directory = BenchFiles.tempDirectory();
        registry = BenchRegistry.start();
        WoodshedProperties properties = BenchProperties.bind(Map.of(
                "upstreams.[" + BenchRegistry.UPSTREAM + "].url", registry.url().toString(),
                "chunk-size", chunkSize,
                "hold-back", holdBack));
        client = new UpstreamClient(properties);
        FileBlobStore store = new FileBlobStore(directory);
        byte[] content = new byte[size];
        new Random(1).nextBytes(content);
        digest = Digest.of(content);
        Path temp = store.newTempFile();
        Files.write(temp, content);
        store.commit(temp, digest);
        service = new BlobService(client, store, new ServedBytes(new SimpleMeterRegistry()), properties);
        // Each checks its own count; the first also has the stored file verified.
        whole();
        ranged();
    }

    @TearDown
    public void tearDown() throws IOException {
        client.close();
        // Anything asked of upstream means the blob was not served from the store.
        int asked = registry.requests("GET") + registry.requests("HEAD");
        registry.close();
        BenchFiles.delete(directory);
        if (asked != 0) {
            throw new IllegalStateException(asked + " upstream requests for a stored blob");
        }
    }

    @Benchmark
    public long whole() throws IOException, InterruptedException {
        return serve(null, 200, size);
    }

    @Benchmark
    public long ranged() throws IOException, InterruptedException {
        return serve("bytes=" + RANGE_START + "-", 206, size - RANGE_START);
    }

    private long serve(String range, int status, long expected) throws IOException, InterruptedException {
        BlobService.Result result = service.open(BenchRegistry.UPSTREAM, REPOSITORY, digest, false, range);
        if (!(result instanceof BlobService.Result.Content content) || content.status() != status) {
            throw new IllegalStateException("status " + status + " expected, got " + result);
        }
        ByteCounter client = new ByteCounter();
        try (content) {
            content.body().writeTo(client);
        }
        if (client.count() != expected) {
            throw new IllegalStateException("sent " + client.count() + " of " + expected + " bytes");
        }
        return client.count();
    }
}
