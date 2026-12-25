package dev.orchard.nursery.kubernetes;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real containers to run the grove scripts in, through docker or podman. Tests are skipped without an
 * engine that can run them.
 */
final class ScriptContainers implements AutoCloseable {

    record Result(int status, String out, String err) {}

    private final List<String> started = new ArrayList<>();
    private String engine;

    /** The engine's command, once a container has been started. */
    String engine() {
        return engine;
    }

    /** The name of a new container of {@code image}; {@code options} go to {@code run}. */
    String start(String image, String... options) throws IOException, InterruptedException {
        if (engine == null) {
            engine = Stream.of("docker", "podman").filter(ScriptContainers::answers).findFirst().orElse(null);
        }
        assumeTrue(engine != null, "no docker or podman engine");
        String name = "orchard-script-test-" + UUID.randomUUID();
        List<String> command = new ArrayList<>(List.of(engine, "run", "-d", "--name", name));
        command.addAll(Arrays.asList(options));
        command.addAll(List.of(image, "sleep", "3600"));
        Result result = run(null, command.toArray(String[]::new));
        assumeTrue(result.status() == 0, () -> "cannot run " + image + ": " + result.err());
        started.add(name);
        return name;
    }

    Result exec(String container, String stdin, String... command) throws IOException, InterruptedException {
        List<String> argv = new ArrayList<>(List.of(engine, "exec", "-i", container));
        argv.addAll(Arrays.asList(command));
        return run(stdin, argv.toArray(String[]::new));
    }

    /** Runs a shell script that must succeed, and returns its output. */
    String sh(String container, String script) throws IOException, InterruptedException {
        Result result = exec(container, null, "sh", "-c", script);
        assertThat(result.status()).as(script + "\n" + result.err()).isZero();
        return result.out();
    }

    /** Copies one of the grove scripts into the container. */
    void install(String container, String script, String path) throws IOException, InterruptedException {
        try (InputStream in = ScriptContainers.class.getResourceAsStream("/kubernetes/" + script)) {
            write(container, path, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    /** Writes an executable file. */
    void write(String container, String path, String content) throws IOException, InterruptedException {
        Result result = exec(container, content, "sh", "-c", "cat >\"$1\" && chmod 755 \"$1\"", "sh", path);
        assertThat(result.status()).as(result.err()).isZero();
    }

    @Override
    public void close() throws IOException, InterruptedException {
        for (String container : started) {
            run(null, engine, "rm", "-f", "-t", "0", container);
        }
    }

    private static boolean answers(String command) {
        try {
            return run(null, command, "info").status() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static Result run(String stdin, String... command) throws IOException, InterruptedException {
        Path out = Files.createTempFile("script", ".out");
        Path err = Files.createTempFile("script", ".err");
        try {
            Process process = new ProcessBuilder(command)
                .redirectOutput(out.toFile()).redirectError(err.toFile()).start();
            try (var input = process.getOutputStream()) {
                if (stdin != null) {
                    input.write(stdin.getBytes(StandardCharsets.UTF_8));
                }
            }
            if (!process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("timed out: " + String.join(" ", command));
            }
            return new Result(process.exitValue(), Files.readString(out), Files.readString(err));
        } finally {
            Files.delete(out);
            Files.delete(err);
        }
    }
}
