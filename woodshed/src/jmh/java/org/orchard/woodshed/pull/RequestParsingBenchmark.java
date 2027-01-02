package org.orchard.woodshed.pull;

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
import org.orchard.woodshed.store.Digest;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * The parsers that run on client and upstream input. {@code long} is the longest input worth parsing: a
 * repository at its length limit, 18-digit ranges, and an oversized digest, which is rejected.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class RequestParsingBenchmark {

    private static final String UPSTREAM = "docker.io";
    private static final String HEX = "0123456789abcdef".repeat(4);
    private static final long BIG = 100_000_000_000_000_000L;

    @Param({"valid", "invalid", "long"})
    public String input;

    private String path;
    private String digest;
    private String range;
    private String contentRange;

    @Setup
    public void setUp() {
        RegistryPath expectedPath = null;
        Optional<Digest> expectedDigest = Optional.empty();
        ByteRange expectedRange = null;
        ContentRange expectedContentRange = null;
        switch (input) {
            case "valid" -> {
                path = "/v2/library/alpine/manifests/3.20";
                expectedPath = new RegistryPath(UPSTREAM, "library/alpine", RegistryPath.Kind.MANIFEST, "3.20");
                digest = "sha256:" + HEX;
                expectedDigest = Optional.of(new Digest(HEX));
                range = "bytes=1048576-2097151";
                expectedRange = new ByteRange(1048576L, 2097151L);
                contentRange = "bytes 1048576-2097151/104857600";
                expectedContentRange = new ContentRange(1048576, 2097151, 104857600L);
            }
            case "invalid" -> {
                path = "/v2/Library/Alpine/manifests/3.20";
                digest = "sha256:" + HEX.substring(1) + "g";
                range = "bytes=0-1,2-3";
                contentRange = "bytes 10-5/100";
            }
            case "long" -> {
                String repository = "abc/".repeat(63) + "abc";
                path = "/v2/" + repository + "/blobs/sha256:" + HEX;
                expectedPath = new RegistryPath(UPSTREAM, repository, RegistryPath.Kind.BLOB, "sha256:" + HEX);
                digest = "sha256:" + HEX.repeat(64);
                range = "bytes=" + BIG + "-" + (BIG + 1);
                expectedRange = new ByteRange(BIG, BIG + 1);
                contentRange = "bytes " + BIG + "-" + (BIG + 1) + "/" + (BIG + 2);
                expectedContentRange = new ContentRange(BIG, BIG + 1, BIG + 2);
            }
            default -> throw new IllegalStateException("unknown input " + input);
        }
        check("RegistryPath", Optional.ofNullable(expectedPath), RegistryPath.parse(UPSTREAM, path));
        check("Digest", expectedDigest, Digest.parse(digest));
        check("ByteRange", Optional.ofNullable(expectedRange), Optional.ofNullable(ByteRange.parse(range)));
        check("ContentRange", Optional.ofNullable(expectedContentRange),
                Optional.ofNullable(ContentRange.parse(contentRange)));
    }

    private void check(String parser, Optional<?> expected, Optional<?> actual) {
        if (!expected.equals(actual)) {
            throw new IllegalStateException(parser + " on " + input + " input: expected " + expected + ", got " + actual);
        }
    }

    @Benchmark
    public Object registryPath() {
        return RegistryPath.parse(UPSTREAM, path);
    }

    @Benchmark
    public Object digest() {
        return Digest.parse(digest);
    }

    @Benchmark
    public Object byteRange() {
        return ByteRange.parse(range);
    }

    @Benchmark
    public Object contentRange() {
        return ContentRange.parse(contentRange);
    }
}
