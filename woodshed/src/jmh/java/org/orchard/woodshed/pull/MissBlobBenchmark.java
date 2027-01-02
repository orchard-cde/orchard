package org.orchard.woodshed.pull;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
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
import java.util.concurrent.TimeUnit;

/**
 * A blob that is not stored, from a loopback upstream: downloaded, stored and tailed for a plain GET, and
 * relayed with verification, storing nothing, for {@code bytes=0-}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class MissBlobBenchmark {

    private static final String REPOSITORY = "library/repository";

    @State(Scope.Thread)
    public static class Miss {

        @Param({"4096", "1048576", "104857600"})
        public int size;

        private Path directory;
        private BenchRegistry registry;
        private UpstreamClient client;
        private FileBlobStore store;
        private BlobService service;
        private Digest digest;
        private int getsBefore;

        @Setup
        public void setUp() throws IOException {
            directory = BenchFiles.tempDirectory();
            registry = BenchRegistry.start();
            digest = registry.blob(size);
            WoodshedProperties properties = BenchProperties.bind(Map.of(
                    "upstreams.[" + BenchRegistry.UPSTREAM + "].url", registry.url().toString(),
                    // Otherwise a full disk turns the download into a relay.
                    "min-free-space", "0B"));
            client = new UpstreamClient(properties);
            store = new FileBlobStore(directory);
            service = new BlobService(client, store, new ServedBytes(new SimpleMeterRegistry()), properties);
        }

        @Setup(Level.Invocation)
        public void count() {
            getsBefore = registry.requests("GET");
        }

        @TearDown
        public void tearDown() throws IOException {
            client.close();
            registry.close();
            BenchFiles.delete(directory);
        }

        long serve(String range, int status) throws IOException, InterruptedException {
            BlobService.Result result = service.open(BenchRegistry.UPSTREAM, REPOSITORY, digest, false, range);
            if (!(result instanceof BlobService.Result.Content content) || content.status() != status) {
                throw new IllegalStateException("status " + status + " expected, got " + result);
            }
            ByteCounter client = new ByteCounter();
            try (content) {
                content.body().writeTo(client);
            }
            if (client.count() != size) {
                throw new IllegalStateException("sent " + client.count() + " of " + size + " bytes");
            }
            return client.count();
        }

        FileBlobStore store() {
            return store;
        }

        Digest digest() {
            return digest;
        }

        void checkFetched() {
            int gets = registry.requests("GET") - getsBefore;
            if (gets != 1) {
                throw new IllegalStateException("expected one upstream GET, saw " + gets);
            }
        }
    }

    /**
     * The download thread commits the file before the last bytes can be sent, so nothing of it is still at
     * work on the store when an invocation ends.
     */
    public static class Download extends Miss {

        /**
         * A download that cannot be stored still serves its client, so the file is what shows that it was.
         * Deleting it makes the next invocation a miss.
         */
        @TearDown(Level.Invocation)
        public void remove() throws IOException {
            checkFetched();
            Files.delete(store().find(digest())
                    .orElseThrow(() -> new IllegalStateException("blob was not stored")));
        }
    }

    public static class Relay extends Miss {

        @TearDown(Level.Invocation)
        public void check() {
            checkFetched();
            if (store().find(digest()).isPresent()) {
                throw new IllegalStateException("a relayed blob was stored");
            }
        }
    }

    @Benchmark
    public long downloadAndTail(Download state) throws IOException, InterruptedException {
        return state.serve(null, 200);
    }

    @Benchmark
    public long relay(Relay state) throws IOException, InterruptedException {
        return state.serve("bytes=0-", 206);
    }
}
