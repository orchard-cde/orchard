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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.orchard.woodshed.store.Digest;
import org.orchard.woodshed.support.BenchFiles;

import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * The check of a stored file before it is served: the first one, which hashes it (from the page cache), and
 * a later one, which only compares its size and modification time.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class VerificationBenchmark {

    @Param({"4096", "1048576", "104857600", "1073741824"})
    public long size;

    private final StoredBlobs stored = new StoredBlobs();
    private Path directory;
    private Path file;
    private Digest digest;

    @Setup
    public void setUp() throws IOException {
        directory = BenchFiles.tempDirectory();
        file = directory.resolve("blob");
        digest = write(file, size);
        expect(true, "a new file");
        // Changed behind its back with the same size and time: only a remembered check still passes.
        FileTime modified = Files.getLastModifiedTime(file);
        flipFirstByte(modified);
        expect(true, "a remembered file");
        stored.forget(digest);
        expect(false, "a forgotten, altered file");
        flipFirstByte(modified);
        expect(true, "the restored file");
    }

    @TearDown
    public void tearDown() throws IOException {
        BenchFiles.delete(directory);
    }

    @Benchmark
    public boolean first() {
        stored.forget(digest);
        return expect(true, "a forgotten file");
    }

    @Benchmark
    public boolean remembered() {
        return expect(true, "a remembered file");
    }

    private boolean expect(boolean intact, String what) {
        if (stored.intact(digest, file) != intact) {
            throw new IllegalStateException("intact was " + !intact + " for " + what);
        }
        return intact;
    }

    private void flipFirstByte(FileTime modified) throws IOException {
        try (RandomAccessFile access = new RandomAccessFile(file.toFile(), "rw")) {
            int first = access.read();
            access.seek(0);
            access.write(first ^ 1);
        }
        Files.setLastModifiedTime(file, modified);
    }

    private static Digest write(Path file, long size) throws IOException {
        byte[] chunk = new byte[64 * 1024];
        Random random = new Random(1);
        MessageDigest sha = Digest.sha256();
        try (OutputStream out = Files.newOutputStream(file)) {
            for (long left = size; left > 0; left -= chunk.length) {
                random.nextBytes(chunk);
                int length = (int) Math.min(chunk.length, left);
                out.write(chunk, 0, length);
                sha.update(chunk, 0, length);
            }
        }
        return new Digest(HexFormat.of().formatHex(sha.digest()));
    }
}
