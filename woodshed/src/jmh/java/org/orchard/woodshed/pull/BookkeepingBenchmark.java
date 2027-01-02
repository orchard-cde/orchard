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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.orchard.woodshed.store.Digest;

import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** The shared state every request passes through, alone and contended. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class BookkeepingBenchmark {

    private static final Instant NOW = Instant.parse("2027-01-01T00:00:00Z");
    private static final Instant LATER = NOW.plusSeconds(3600);

    /** A full set of windows, none of which has passed, so that no operation changes its size. */
    @State(Scope.Benchmark)
    public static class Windows {

        @Param({"10", "1000", "100000"})
        public int entries;

        private DigestWindows windows;
        private Digest[] digests;

        @Setup
        public void setUp() {
            windows = new DigestWindows(entries);
            digests = new Digest[entries];
            for (int i = 0; i < entries; i++) {
                digests[i] = new Digest(String.format("%064x", i));
                windows.open(digests[i], LATER);
            }
            windows.open(digests[0], LATER);
            windows.expire(NOW);
            for (Digest digest : digests) {
                if (!windows.isOpen(digest, NOW)) {
                    throw new IllegalStateException("window not open: " + digest);
                }
            }
            DigestWindows passed = new DigestWindows(1);
            passed.open(digests[0], NOW);
            passed.expire(LATER);
            if (passed.isOpen(digests[0], NOW.minusSeconds(1))) {
                throw new IllegalStateException("passed window was not forgotten");
            }
        }

        private Digest any() {
            return digests[ThreadLocalRandom.current().nextInt(digests.length)];
        }
    }

    @State(Scope.Benchmark)
    public static class Meters {

        private ServedBytes served;

        @Setup
        public void setUp() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            served = new ServedBytes(registry);
            served.add(true, "docker.io", 42);
            double count = registry.get("woodshed.bytes.served")
                    .tags("source", "cache", "upstream", "docker.io").counter().count();
            if (count != 42) {
                throw new IllegalStateException("expected 42 bytes served, counted " + count);
            }
        }
    }

    @Benchmark
    @Threads(1)
    public boolean isOpen(Windows state) {
        return state.windows.isOpen(state.any(), NOW);
    }

    @Benchmark
    @Threads(16)
    public boolean isOpenContended(Windows state) {
        return state.windows.isOpen(state.any(), NOW);
    }

    @Benchmark
    @Threads(1)
    public void open(Windows state) {
        state.windows.open(state.any(), LATER);
    }

    @Benchmark
    @Threads(16)
    public void openContended(Windows state) {
        state.windows.open(state.any(), LATER);
    }

    @Benchmark
    @Threads(1)
    public void expire(Windows state) {
        state.windows.expire(NOW);
    }

    @Benchmark
    @Threads(16)
    public void expireContended(Windows state) {
        state.windows.expire(NOW);
    }

    @Benchmark
    @Threads(1)
    public void servedBytes(Meters state) {
        state.served.add(true, "docker.io", 65536);
    }

    @Benchmark
    @Threads(16)
    public void servedBytesContended(Meters state) {
        state.served.add(true, "docker.io", 65536);
    }
}
