package org.orchard.woodshed.pull;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.orchard.woodshed.store.Digest;
import org.orchard.woodshed.store.FileManifestStore;
import org.orchard.woodshed.support.BenchFiles;
import org.orchard.woodshed.support.BenchProperties;
import org.orchard.woodshed.support.BenchRegistry;
import org.orchard.woodshed.upstream.UpstreamClient;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** A manifest by digest and by tag, from the store and from a loopback upstream. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class ManifestResolveBenchmark {

    private static final String REPOSITORY = "library/repository";
    private static final String TAG = "latest";

    public abstract static class Service {

        Path directory;
        BenchRegistry registry;
        private UpstreamClient client;
        ManifestService service;
        Digest digest;

        void start() throws IOException {
            directory = BenchFiles.tempDirectory();
            registry = BenchRegistry.start();
            digest = registry.manifest(TAG);
            client = new UpstreamClient(BenchProperties.bind(
                    Map.of("upstreams.[" + BenchRegistry.UPSTREAM + "].url", registry.url().toString())));
            service = new ManifestService(client, new FileManifestStore(directory));
        }

        ManifestService.Result resolve(String reference, boolean cached) throws InterruptedException {
            ManifestService.Result result = service.resolve(BenchRegistry.UPSTREAM, REPOSITORY, reference, null);
            if (!(result instanceof ManifestService.Result.Found found) || found.cached() != cached
                    || !found.manifest().digest().equals(digest)) {
                throw new IllegalStateException("cached=" + cached + " expected, got " + result);
            }
            return result;
        }

        void emptyStore() throws IOException {
            BenchFiles.deleteFiles(directory.resolve("manifests"));
            BenchFiles.deleteFiles(directory.resolve("tags"));
        }

        void stop() throws IOException {
            client.close();
            registry.close();
            BenchFiles.delete(directory);
        }
    }

    @State(Scope.Thread)
    public static class Stored extends Service {

        private long tagLookups;
        private int headsBefore;

        @Setup
        public void setUp() throws IOException, InterruptedException {
            start();
            resolve(TAG, false);
            resolve(TAG, true);
            resolve(digest.toString(), true);
        }

        @Setup(Level.Iteration)
        public void count() {
            tagLookups = 0;
            headsBefore = registry.requests("HEAD");
        }

        /**
         * A tag that upstream cannot revalidate is still served from the store, so the result alone does not
         * show that the HEAD worked.
         */
        @TearDown(Level.Iteration)
        public void check() {
            int heads = registry.requests("HEAD") - headsBefore;
            if (heads != tagLookups || registry.failures() != 0) {
                throw new IllegalStateException(tagLookups + " tag lookups, " + heads + " HEAD requests, "
                        + registry.failures() + " upstream failures");
            }
        }

        @TearDown
        public void tearDown() throws IOException {
            stop();
        }
    }

    /**
     * The service still answers when it cannot store what it fetched, so the subclasses look in the store after
     * each invocation.
     */
    public abstract static class NotStored extends Service {

        @Setup
        public void setUp() throws IOException {
            start();
        }

        @Setup(Level.Invocation)
        public void forget() throws IOException {
            emptyStore();
        }

        @TearDown
        public void tearDown() throws IOException {
            stop();
        }

        void checkManifestSaved() {
            if (new FileManifestStore(directory).find(digest).isEmpty()) {
                throw new IllegalStateException("the manifest was not stored");
            }
        }
    }

    @State(Scope.Thread)
    public static class NotStoredByDigest extends NotStored {

        @TearDown(Level.Invocation)
        public void check() {
            checkManifestSaved();
        }
    }

    /** A tag is recorded for a lookup by tag only. */
    @State(Scope.Thread)
    public static class NotStoredByTag extends NotStored {

        @TearDown(Level.Invocation)
        public void check() {
            checkManifestSaved();
            Optional<Digest> tagged = new FileManifestStore(directory).findTag(BenchRegistry.UPSTREAM, REPOSITORY, TAG);
            if (!tagged.equals(Optional.of(digest))) {
                throw new IllegalStateException("the tag was not recorded, found " + tagged);
            }
        }
    }

    @Benchmark
    public ManifestService.Result byDigestStored(Stored state) throws InterruptedException {
        return state.resolve(state.digest.toString(), true);
    }

    @Benchmark
    public ManifestService.Result byTagStored(Stored state) throws InterruptedException {
        state.tagLookups++;
        return state.resolve(TAG, true);
    }

    @Benchmark
    public ManifestService.Result byDigestNotStored(NotStoredByDigest state) throws InterruptedException {
        return state.resolve(state.digest.toString(), false);
    }

    @Benchmark
    public ManifestService.Result byTagNotStored(NotStoredByTag state) throws InterruptedException {
        return state.resolve(TAG, false);
    }
}
