package org.orchard.woodshed.upstream;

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
import org.orchard.woodshed.support.BenchProperties;
import org.orchard.woodshed.support.BenchRegistry;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/** One {@code HEAD} of a manifest on a loopback registry that requires a token. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class UpstreamClientBenchmark {

    private static final String TAG = "latest";

    /** The token is cached before measurement starts. */
    @State(Scope.Thread)
    public static class CachedToken {

        private BenchRegistry registry;
        private UpstreamClient client;
        private int tokenRequests;

        @Setup
        public void setUp() throws IOException, InterruptedException {
            registry = registry();
            client = client(registry, Map.of());
            head(client, "library/repository");
            tokenRequests = registry.requests("GET");
            if (tokenRequests != 1) {
                throw new IllegalStateException("expected one token request, saw " + tokenRequests);
            }
        }

        @TearDown(Level.Iteration)
        public void check() {
            if (registry.requests("GET") != tokenRequests) {
                throw new IllegalStateException("the cached token was not used");
            }
        }

        @TearDown
        public void tearDown() {
            client.close();
            registry.close();
        }
    }

    /** A client that has seen no challenge, so that it is challenged, fetches a token and asks again. */
    @State(Scope.Thread)
    public static class FreshClient {

        private BenchRegistry registry;
        private UpstreamClient client;
        private int tokenRequests;

        @Setup
        public void setUp() throws IOException {
            registry = registry();
        }

        @Setup(Level.Invocation)
        public void newClient() {
            client = client(registry, Map.of());
            tokenRequests = registry.requests("GET");
        }

        @TearDown(Level.Invocation)
        public void closeClient() {
            client.close();
            if (registry.requests("GET") != tokenRequests + 1) {
                throw new IllegalStateException("no token was fetched");
            }
        }

        @TearDown
        public void tearDown() {
            registry.close();
        }
    }

    /**
     * Repositories picked at random from more than either cache holds, so that the hit rate follows
     * {@code cache-entries}.
     */
    @State(Scope.Thread)
    public static class ManyRepositories {

        private static final int REPOSITORIES = 300;

        @Param({"1", "256"})
        public int cacheEntries;

        private final Random random = new Random(1);
        private BenchRegistry registry;
        private UpstreamClient client;

        @Setup
        public void setUp() throws IOException, InterruptedException {
            registry = registry();
            client = client(registry, Map.of("cache-entries", Integer.toString(cacheEntries)));
            for (int i = 0; i < REPOSITORIES; i++) {
                head(client, "library/repository-" + i);
            }
            // The two caches, scopes and tokens, are each bounded by cache-entries.
            if (client.cacheEntries() != 2 * cacheEntries) {
                throw new IllegalStateException("caches hold " + client.cacheEntries() + " entries");
            }
        }

        @TearDown
        public void tearDown() {
            client.close();
            registry.close();
        }
    }

    @Benchmark
    public int cachedToken(CachedToken state) throws IOException, InterruptedException {
        return head(state.client, "library/repository");
    }

    @Benchmark
    public int firstExchange(FreshClient state) throws IOException, InterruptedException {
        return head(state.client, "library/repository");
    }

    @Benchmark
    public int manyRepositories(ManyRepositories state) throws IOException, InterruptedException {
        return head(state.client, "library/repository-" + state.random.nextInt(ManyRepositories.REPOSITORIES));
    }

    private static BenchRegistry registry() throws IOException {
        BenchRegistry registry = BenchRegistry.start();
        registry.manifest(TAG);
        registry.requireToken(true);
        return registry;
    }

    private static UpstreamClient client(BenchRegistry registry, Map<String, String> settings) {
        Map<String, String> all = new HashMap<>(settings);
        all.put("upstreams.[" + BenchRegistry.UPSTREAM + "].url", registry.url().toString());
        return new UpstreamClient(BenchProperties.bind(all));
    }

    private static int head(UpstreamClient client, String repository) throws IOException, InterruptedException {
        try (UpstreamResponse response = client.exchange(BenchRegistry.UPSTREAM, "HEAD", repository,
                "manifests/" + TAG, Map.of())) {
            if (response.status() != 200) {
                throw new IllegalStateException("status " + response.status());
            }
            return response.status();
        }
    }
}
