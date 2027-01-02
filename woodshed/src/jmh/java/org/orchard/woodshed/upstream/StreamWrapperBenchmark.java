package org.orchard.woodshed.upstream;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** What each upstream body wrapper adds to reading 1 MiB from memory, in the server's default chunks. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class StreamWrapperBenchmark {

    private static final int SIZE = 1024 * 1024;

    private final byte[] content = new byte[SIZE];
    private final byte[] buffer = new byte[64 * 1024];
    private ScheduledThreadPoolExecutor timer;

    @Setup
    public void setUp() throws IOException {
        // Configured as UpstreamClient configures its own.
        timer = new ScheduledThreadPoolExecutor(1);
        timer.setRemoveOnCancelPolicy(true);
        check("bare", bare());
        check("minimumProgress", minimumProgress());
        check("idleTimeout", idleTimeout());
    }

    @TearDown
    public void tearDown() {
        timer.shutdownNow();
    }

    private static void check(String stream, long read) {
        if (read != SIZE) {
            throw new IllegalStateException(stream + " read " + read + " of " + SIZE + " bytes");
        }
    }

    @Benchmark
    public long bare() throws IOException {
        return drain(new ByteArrayInputStream(content));
    }

    @Benchmark
    public long minimumProgress() throws IOException {
        return drain(new MinimumProgressInputStream(new ByteArrayInputStream(content), Clock.systemUTC(), 65536,
                OptionalLong.of(SIZE)));
    }

    @Benchmark
    public long idleTimeout() throws IOException {
        return drain(new IdleTimeoutInputStream(new ByteArrayInputStream(content), Duration.ofSeconds(30), timer));
    }

    private long drain(InputStream in) throws IOException {
        long total = 0;
        try (in) {
            for (int read; (read = in.read(buffer)) >= 0; ) {
                total += read;
            }
        }
        return total;
    }
}
