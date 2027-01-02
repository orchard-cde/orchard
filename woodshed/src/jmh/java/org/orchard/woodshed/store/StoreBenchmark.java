package org.orchard.woodshed.store;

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
import org.orchard.woodshed.support.BenchFiles;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Writing to and reading from the file stores. Writes include an fsync, so their cost is that of the file
 * system under {@code java.io.tmpdir}, which Gradle puts in the module's build directory. Reads come from the
 * page cache.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class StoreBenchmark {

    private static final int CHUNK = 64 * 1024;

    /** A store that is empty at the start of every invocation. */
    @State(Scope.Thread)
    public static class NewBlob {

        @Param({"4096", "1048576", "104857600"})
        public int size;

        private Path directory;
        private FileBlobStore store;
        private byte[] content;
        private Digest digest;

        @Setup
        public void setUp() throws IOException {
            directory = BenchFiles.tempDirectory();
            store = new FileBlobStore(directory);
            content = random(size);
            digest = Digest.of(content);
        }

        /** Fails the benchmark if the invocation did not leave the whole blob in the store. */
        @TearDown(Level.Invocation)
        public void remove() throws IOException {
            Path stored = store.find(digest).orElseThrow(() -> new IllegalStateException("blob not committed"));
            if (Files.size(stored) != size) {
                throw new IllegalStateException("stored " + Files.size(stored) + " of " + size + " bytes");
            }
            Files.delete(stored);
        }

        @TearDown
        public void tearDown() throws IOException {
            BenchFiles.delete(directory);
        }
    }

    /** Sizes stop at {@link ManifestStore#MAX_BYTES}. */
    @State(Scope.Thread)
    public static class NewManifest {

        @Param({"4096", "1048576", "4194304"})
        public int size;

        private Path directory;
        private FileManifestStore store;
        private ManifestStore.Manifest manifest;

        @Setup
        public void setUp() throws IOException {
            directory = BenchFiles.tempDirectory();
            store = new FileManifestStore(directory);
            manifest = manifest(size);
        }

        /** Fails the benchmark if the invocation did not leave a manifest that can be read. */
        @TearDown(Level.Invocation)
        public void remove() throws IOException {
            check(store, manifest);
            BenchFiles.deleteFiles(directory.resolve("manifests"));
        }

        @TearDown
        public void tearDown() throws IOException {
            BenchFiles.delete(directory);
        }
    }

    @State(Scope.Thread)
    public static class SavedManifest {

        @Param({"4096", "1048576", "4194304"})
        public int size;

        private Path directory;
        private FileManifestStore store;
        private Digest digest;

        @Setup
        public void setUp() throws IOException {
            directory = BenchFiles.tempDirectory();
            store = new FileManifestStore(directory);
            ManifestStore.Manifest manifest = manifest(size);
            store.save(manifest);
            check(store, manifest);
            digest = manifest.digest();
        }

        @TearDown
        public void tearDown() throws IOException {
            BenchFiles.delete(directory);
        }
    }

    /** {@code newTempFile}, {@code write} in the server's default chunks, then {@code commit}. */
    @Benchmark
    public void commitBlob(NewBlob state) throws IOException {
        Path temp = state.store.newTempFile();
        try (OutputStream out = state.store.write(temp)) {
            for (int offset = 0; offset < state.size; offset += CHUNK) {
                out.write(state.content, offset, Math.min(CHUNK, state.size - offset));
            }
        }
        state.store.commit(temp, state.digest);
    }

    @Benchmark
    public void saveManifest(NewManifest state) throws IOException {
        state.store.save(state.manifest);
    }

    @Benchmark
    public ManifestStore.Manifest findManifest(SavedManifest state) {
        return state.store.find(state.digest).orElseThrow(() -> new IllegalStateException("manifest not found"));
    }

    private static byte[] random(int size) {
        byte[] content = new byte[size];
        new Random(1).nextBytes(content);
        return content;
    }

    private static ManifestStore.Manifest manifest(int size) {
        byte[] body = random(size);
        return new ManifestStore.Manifest(Digest.of(body), "application/vnd.oci.image.manifest.v1+json", body);
    }

    private static void check(ManifestStore store, ManifestStore.Manifest expected) {
        ManifestStore.Manifest found = store.find(expected.digest())
                .orElseThrow(() -> new IllegalStateException("manifest not found"));
        if (!Arrays.equals(found.body(), expected.body()) || !found.mediaType().equals(expected.mediaType())) {
            throw new IllegalStateException("manifest read back differs");
        }
    }
}
