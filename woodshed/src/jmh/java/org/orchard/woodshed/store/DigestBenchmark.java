package org.orchard.woodshed.store;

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
import org.openjdk.jmh.annotations.Warmup;

import java.security.MessageDigest;
import java.util.Random;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class DigestBenchmark {

    @Param({"4096", "1048576", "104857600"})
    public int size;

    private byte[] content;

    @Setup
    public void setUp() {
        content = new byte[size];
        new Random(1).nextBytes(content);
        // Hashed in two pieces, so the expectation does not come from the call under test.
        MessageDigest sha = Digest.sha256();
        sha.update(content, 0, size / 2);
        sha.update(content, size / 2, size - size / 2);
        Digest digest = Digest.of(content);
        if (!digest.matches(sha)) {
            throw new IllegalStateException("wrong digest of " + size + " bytes: " + digest);
        }
    }

    @Benchmark
    public Digest of() {
        return Digest.of(content);
    }
}
