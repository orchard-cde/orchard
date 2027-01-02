package org.orchard.integration;

import org.orchard.api.dto.GroveResponse;
import org.orchard.api.dto.ProviderInstanceResponse;
import org.orchard.e2e.ContainerPrerequisiteExtension;
import org.orchard.e2e.FenceLoginE2ETest;
import org.orchard.e2e.GroveClient;
import org.orchard.trellis.OrchardApplication;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.keyprovider.FileKeyPairProvider;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.FileSystemUtils;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;

/**
 * SSH into a container grove through a real gateway and the grove's acorn daemon, with fence
 * issuing the daemon's secret. Runs on whichever engine the container provider resolves, so
 * covering both docker and podman takes one run on each.
 */
@SpringBootTest(
    classes = OrchardApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@AutoConfigureTestRestTemplate
@ActiveProfiles({"devserver", "e2etest"})
@ExtendWith(ContainerPrerequisiteExtension.class)
class AcornE2ETest {

    private static final int GATEWAY_SSH_PORT = freePort();
    private static final int ACORN_PORT = freePort();
    private static final int FENCE_PORT = freePort();
    private static final String FENCE_URL = "http://localhost:" + FENCE_PORT;
    private static final String GATEWAY_CLIENT_SECRET = "e2e-gateway-secret";
    private static final String TRELLIS_CLIENT_SECRET = "e2e-trellis-" + UUID.randomUUID();
    private static final Duration SSH_TIMEOUT = Duration.ofSeconds(60);
    /** Longer than acorn's longest reconnect backoff, which is a minute. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofMinutes(3);

    private static final Path SCRATCH = newScratch();
    private static final Path CA_FILE = SCRATCH.resolve("gateway-ca.pem");

    /** Listens on a port of its own choosing, prints it, and echoes every connection to its end. */
    private static final String ECHO_SERVER = """
        import java.net.InetAddress;
        import java.net.ServerSocket;

        class Echo {
            public static void main(String[] args) throws Exception {
                try (var server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
                    System.out.println(server.getLocalPort());
                    System.out.flush();
                    while (true) {
                        var client = server.accept();
                        new Thread(() -> {
                            try (client) {
                                client.getInputStream().transferTo(client.getOutputStream());
                                client.shutdownOutput();
                            } catch (Exception e) {
                                e.printStackTrace();
                            }
                        }).start();
                    }
                }
            }
        }
        """;

    private static ConfigurableApplicationContext fence;
    private static Process gateway;

    @Autowired
    private TestRestTemplate restTemplate;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void acorn(DynamicPropertyRegistry registry) {
        registry.add("orchard.gateway.ssh-port", () -> GATEWAY_SSH_PORT);
        registry.add("orchard.acorn.enabled", () -> true);
        registry.add("orchard.acorn.ca-file", CA_FILE::toString);
        registry.add("orchard.acorn.fence.base-url", () -> FENCE_URL);
        registry.add("orchard.acorn.fence.client-secret", () -> TRELLIS_CLIENT_SECRET);
    }

    @BeforeAll
    static void startFence() {
        fence = FenceLoginE2ETest.startFence(FENCE_PORT, SCRATCH.resolve("signing-key.jwk").toString(),
            GATEWAY_CLIENT_SECRET,
            "--fence.trellis-client.client-id=orchard-trellis",
            "--fence.trellis-client.client-secret=" + TRELLIS_CLIENT_SECRET,
            "--orchard.fence.agent-secrets-path=" + SCRATCH.resolve("acorn-secrets"));
    }

    @AfterAll
    static void stopGatewayAndFence() throws Exception {
        stopGateway();
        if (fence != null) {
            fence.close();
        }
        FileSystemUtils.deleteRecursively(SCRATCH);
    }

    @Test
    @Timeout(value = 45, unit = TimeUnit.MINUTES)
    void containerGroveServesSshThroughAcornAcrossGatewayAndGroveRestarts() throws Exception {
        String trellisUrl = "http://localhost:" + port;
        GroveClient groves = new GroveClient(trellisUrl);
        configureContainerProvider(groves);
        startGateway(trellisUrl);

        UUID groveId = groves.plant("container");
        try {
            GroveResponse flourishing = groves.awaitRooted(groveId, "flourishing");
            assertThat(flourishing.fruits()).as("flourishing: fruits").isNotEmpty();
            Ssh ssh = registerSshKey(groves, groveId);
            Trowel trowel = registerTrowelSshKey(trellisUrl, groveId);
            assertThat(flourishing.sshConnectionString())
                .as("trowel runs the ssh it finds on PATH, which is what keeps this test's ssh isolated")
                .startsWith("ssh ");

            assertSshFeatures(ssh, "flourishing");
            assertTrowelConnect(trowel, "flourishing");

            stopGateway();
            startGateway(trellisUrl);
            assertSshFeatures(ssh, "gateway restart");
            assertTrowelConnect(trowel, "gateway restart");

            groves.stopAndAwaitDormant(groveId);
            groves.start(groveId);
            groves.awaitRooted(groveId, "start");
            assertSshFeatures(ssh, "grove start");
            assertTrowelConnect(trowel, "grove start");

            groves.clearAndAwaitCleared(groveId);
        } finally {
            groves.clearQuietly(groveId);
        }
    }

    private static void configureContainerProvider(GroveClient groves) {
        groves.configureContainer(SCRATCH.resolve("plots"));
        ProviderInstanceResponse container = groves.provider("container");
        Map<String, Object> config = new LinkedHashMap<>(container.config());
        // Podman resolves this alias by itself; for docker the grove's container is given it.
        config.put("gatewayUrl", "wss://host.docker.internal:" + ACORN_PORT + "/acorn/v1/connect");
        groves.updateProvider(container, config);
    }

    private void assertSshFeatures(Ssh ssh, String step) throws Exception {
        // Planting and starting do not wait for acorn, and after a gateway restart it backs off.
        await().atMost(CONNECT_TIMEOUT).pollInterval(Duration.ofSeconds(2))
            .untilAsserted(() -> assertThat(ssh.run("true", "").exit()).as("%s: acorn connected", step).isZero());

        assertExecExitCode(ssh, step);
        assertStdinEof(ssh, step);
        assertPtyShellAndResize(ssh, step);
        assertSftp(ssh, step);
        assertLocalForward(ssh, step);
    }

    private static void assertExecExitCode(Ssh ssh, String step) throws Exception {
        Result result = ssh.run("echo out; echo err >&2; exit 7", "");
        assertThat(result.out()).as("%s: exec stdout (%s)", step, result).isEqualTo("out\n");
        assertThat(result.err()).as("%s: exec stderr (%s)", step, result).isEqualTo("err\n");
        assertThat(result.exit()).as("%s: exec exit code (%s)", step, result).isEqualTo(7);
    }

    /** {@code echo hi | ssh <grove> cat}: the end of input reaches the command. */
    private static void assertStdinEof(Ssh ssh, String step) throws Exception {
        Result result = ssh.run("cat", "hi\n");
        assertThat(result.out()).as("%s: echo hi | ssh cat (%s)", step, result).isEqualTo("hi\n");
        assertThat(result.exit()).as("%s: echo hi | ssh cat exit code (%s)", step, result).isZero();
    }

    /** Through MINA's client: the ssh binary has no window to resize without a local terminal. */
    private static void assertPtyShellAndResize(Ssh ssh, String step) throws Exception {
        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
            client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
            client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
            client.start();
            try (ClientSession session = client.connect(ssh.groveId().toString(), "localhost", GATEWAY_SSH_PORT)
                    .verify(SSH_TIMEOUT).getSession()) {
                for (KeyPair key : new FileKeyPairProvider(ssh.key()).loadKeys(null)) {
                    session.addPublicKeyIdentity(key);
                }
                session.auth().verify(SSH_TIMEOUT);
                try (ChannelShell shell = session.createShellChannel()) {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    shell.setPtyType("xterm");
                    shell.setPtyColumns(80);
                    shell.setPtyLines(24);
                    shell.setOut(output);
                    shell.setErr(output);
                    shell.open().verify(SSH_TIMEOUT);
                    OutputStream input = shell.getInvertedIn();

                    type(input, "tty; stty size\n");
                    await().atMost(SSH_TIMEOUT).untilAsserted(() -> assertThat(output.toString())
                        .as("%s: shell has a PTY of the requested size", step).contains("/dev/pts/", "24 80"));

                    shell.sendWindowChange(100, 40);
                    // Asked again until the change, which travels beside the input, has arrived.
                    await().atMost(SSH_TIMEOUT).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
                        type(input, "stty size\n");
                        assertThat(output.toString()).as("%s: shell sees the resize", step).contains("40 100");
                    });

                    type(input, "exit 5\n");
                    assertThat(shell.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), SSH_TIMEOUT))
                        .as("%s: shell closed", step).contains(ClientChannelEvent.CLOSED);
                    assertThat(shell.getExitStatus()).as("%s: shell exit code", step).isEqualTo(5);
                }
            }
        }
    }

    private static void type(OutputStream input, String text) throws IOException {
        input.write(text.getBytes(StandardCharsets.UTF_8));
        input.flush();
    }

    /** Several windows of random bytes each way, checked in the grove as well as after the read back. */
    private static void assertSftp(Ssh ssh, String step) throws Exception {
        byte[] content = randomBytes(4 << 20);
        Path sent = Files.write(SCRATCH.resolve("sftp-sent"), content);
        Path received = SCRATCH.resolve("sftp-received");
        Files.setPosixFilePermissions(sent, PosixFilePermissions.fromString("rw-rw-r--"));
        Files.deleteIfExists(received);

        Path batch = Files.writeString(SCRATCH.resolve("sftp-batch"), "put " + sent + " acorn-e2e.bin\n");
        Result put = ssh.sftp(batch);
        assertThat(put.exit()).as("%s: sftp put (%s)", step, put).isZero();
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        // SFTP resolves a relative path against the home directory, while exec starts in the workspace.
        Result sum = ssh.run("sha256sum \"$HOME/acorn-e2e.bin\"", "");
        assertThat(sum.out()).as("%s: sftp write reached the grove (%s)", step, sum).startsWith(sha256);

        // The upload is 0664; the daemon's own umask 077 would leave it readable by its owner alone.
        Result mode = ssh.run("stat -c %a \"$HOME/acorn-e2e.bin\"", "");
        assertThat(Integer.parseInt(mode.out().strip(), 8) & 044)
            .as("%s: sftp upload keeps group and other read (%s)", step, mode).isEqualTo(044);

        Files.writeString(batch, "get acorn-e2e.bin " + received + "\nrm acorn-e2e.bin\n");
        Result get = ssh.sftp(batch);
        assertThat(get.exit()).as("%s: sftp get (%s)", step, get).isZero();
        assertThat(received).as("%s: sftp read", step).hasBinaryContent(content);
    }

    private static void assertLocalForward(Ssh ssh, String step) throws Exception {
        Process server = ssh.start(List.of(), "cat > /tmp/Echo.java && exec java /tmp/Echo.java");
        try {
            try (OutputStream in = server.getOutputStream()) {
                in.write(ECHO_SERVER.getBytes(StandardCharsets.UTF_8));
            }
            var lines = new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8));
            String remotePort = CompletableFuture.supplyAsync(() -> {
                try {
                    return lines.readLine();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }).get(SSH_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(remotePort).as("%s: echo server in the grove", step).isNotNull().matches("\\d+");

            int localPort = freePort();
            Process forward = ssh.start(List.of("-N", "-o", "ExitOnForwardFailure=yes",
                "-L", "127.0.0.1:" + localPort + ":127.0.0.1:" + remotePort), null);
            try {
                await().atMost(SSH_TIMEOUT).ignoreExceptions().until(() -> accepts(localPort));
                assertEcho(localPort, randomBytes(1 << 20), step);
            } finally {
                forward.destroyForcibly().waitFor();
            }
        } finally {
            server.destroyForcibly().waitFor();
        }
    }

    private static void assertEcho(int localPort, byte[] content, String step) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", localPort)) {
            socket.setSoTimeout((int) SSH_TIMEOUT.toMillis());
            CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> {
                try {
                    socket.getOutputStream().write(content);
                    socket.shutdownOutput();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            assertThat(socket.getInputStream().readAllBytes()).as("%s: -L round trip", step).isEqualTo(content);
            writer.get(SSH_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private Ssh registerSshKey(GroveClient groves, UUID groveId) throws Exception {
        Path key = SCRATCH.resolve("cultivator-key");
        Process keygen = new ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", key.toString())
            .inheritIO().start();
        assertThat(keygen.waitFor()).as("ssh-keygen exit code").isZero();
        groves.registerSshKey("e2e", Files.readString(Path.of(key + ".pub")).trim());

        String block = restTemplate.getForObject("/api/groves/" + groveId + "/ssh-config", String.class);
        String alias = block.lines().filter(line -> line.startsWith("Host ")).findFirst().orElseThrow()
            .substring("Host ".length()).trim();
        Path config = Files.writeString(SCRATCH.resolve("ssh_config"), block);
        return new Ssh(groveId, key, List.of("-F", config.toString(), "-i", key.toString(),
            "-o", "IdentitiesOnly=yes", "-o", "IdentityAgent=none", "-o", "BatchMode=yes",
            "-o", "StrictHostKeyChecking=no", "-o", "UserKnownHostsFile=/dev/null", "-o", "LogLevel=ERROR"),
            alias);
    }

    /**
     * {@code trowel ssh-key add} under a home of the test's own. {@code trowel grove connect} takes
     * no ssh options, and OpenSSH finds its home in the password database rather than in HOME, so
     * an {@code ssh} first on trowel's PATH points it at a config and known_hosts of the test's own.
     */
    private static Trowel registerTrowelSshKey(String trellisUrl, UUID groveId) throws Exception {
        Path home = Files.createDirectories(SCRATCH.resolve("trowel-home"));
        Path bin = Files.createDirectories(SCRATCH.resolve("trowel-bin"));
        Path knownHosts = SCRATCH.resolve("trowel-known-hosts");
        Path config = Files.writeString(SCRATCH.resolve("trowel-ssh-config"), """
            UserKnownHostsFile %s
            GlobalKnownHostsFile /dev/null
            IdentityAgent none
            BatchMode yes
            LogLevel ERROR
            """.formatted(knownHosts));
        String realSsh = Arrays.stream(System.getenv("PATH").split(File.pathSeparator))
            .map(directory -> Path.of(directory, "ssh"))
            .filter(Files::isExecutable)
            .findFirst().orElseThrow().toString();
        Path shim = Files.writeString(bin.resolve("ssh"),
            "#!/bin/sh\nexec '%s' -F '%s' \"$@\"\n".formatted(realSsh, config));
        Files.setPosixFilePermissions(shim, PosixFilePermissions.fromString("rwx------"));

        Trowel trowel = new Trowel(trellisUrl, groveId, home, bin, knownHosts);
        Result add = execute(trowel.process(trowel.argv("ssh-key", "add", "--name", "e2e-trowel")), "", true);
        assertThat(add.exit()).as("trowel ssh-key add (%s)", add).isZero();
        return trowel;
    }

    /**
     * {@code trowel grove connect} into OpenSSH, with and without a terminal. It passes no command
     * or options on to ssh, so what the grove is to run is typed at its shell.
     */
    private static void assertTrowelConnect(Trowel trowel, String step) throws Exception {
        List<String> connect = trowel.argv("grove", "connect", trowel.groveId().toString());

        // Exact output: an echo of the input, a prompt or a merged stderr would all show in it.
        Result piped = execute(trowel.process(connect),
            "if [ -t 0 ]; then echo tty; fi; echo trowel-out; echo trowel-err >&2; exit 7\n", true);
        assertThat(piped.exit()).as("%s: trowel connect exit code (%s)", step, piped).isEqualTo(7);
        // trowel's own preamble ends at the first blank line; the rest is what ssh wrote.
        assertThat(piped.out().substring(piped.out().indexOf("\n\n") + 2))
            .as("%s: trowel connect stdout (%s)", step, piped).isEqualTo("trowel-out\n");
        assertThat(piped.err()).as("%s: trowel connect stderr (%s)", step, piped).isEqualTo("trowel-err\n");

        // script(1) supplies the local terminal without which ssh asks for no PTY. Its input stays
        // open until the session ends.
        String command = connect.stream().map(argument -> "'" + argument + "'").collect(Collectors.joining(" "));
        Result terminal = execute(
            trowel.process(List.of("script", "-qec", "stty cols 80 rows 24; exec " + command, "/dev/null")),
            "tty; stty size; exit 5\n", false);
        assertThat(terminal.exit()).as("%s: trowel connect PTY exit code (%s)", step, terminal).isEqualTo(5);
        assertThat(terminal.out()).as("%s: trowel connect gets a PTY of the terminal's size", step)
            .contains("/dev/pts/", "24 80");

        assertThat(trowel.knownHosts()).as("%s: ssh used the test's known_hosts", step).isNotEmptyFile();
    }

    private static Path gatewayLog() {
        return SCRATCH.resolve("gateway.log");
    }

    private static void startGateway(String trellisUrl) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-jar", System.getProperty("orchard.e2e.gateway-jar"));
        Map<String, String> env = builder.environment();
        env.put("GATEWAY_SSH_PORT", String.valueOf(GATEWAY_SSH_PORT));
        env.put("GATEWAY_ADMIN_PORT", String.valueOf(freePort()));
        env.put("GATEWAY_ACORN_PORT", String.valueOf(ACORN_PORT));
        env.put("GATEWAY_ACORN_CA_PATH", CA_FILE.toString());
        env.put("GATEWAY_HOST_KEY_PATH", SCRATCH.resolve("gateway-host-key").toString());
        env.put("GATEWAY_FENCE_ISSUER_URI", FENCE_URL);
        env.put("GATEWAY_OAUTH2_CLIENT_SECRET", GATEWAY_CLIENT_SECRET);
        env.put("GATEWAY_TRELLIS_BASE_URL", trellisUrl);
        env.remove("GATEWAY_ACORN_TLS_CERT");
        env.remove("GATEWAY_ACORN_TLS_KEY");
        builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(gatewayLog().toFile()));
        gateway = builder.start();
        // The gateway keeps serving SSH when its acorn listener cannot start, so both are awaited.
        await().atMost(Duration.ofMinutes(2))
            .failFast(() -> assertThat(gateway.isAlive())
                .as("gateway exited; its log:%n%s", Files.readString(gatewayLog())).isTrue())
            .ignoreExceptions()
            .until(() -> accepts(GATEWAY_SSH_PORT) && accepts(ACORN_PORT));
    }

    private static void stopGateway() throws InterruptedException {
        if (gateway != null) {
            gateway.destroy();
            if (!gateway.waitFor(10, TimeUnit.SECONDS)) {
                gateway.destroyForcibly().waitFor();
            }
        }
    }

    private static boolean accepts(int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            return true;
        }
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new Random().nextBytes(bytes);
        return bytes;
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path newScratch() {
        try {
            return Files.createTempDirectory("orchard-e2e-acorn");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private record Result(int exit, String out, String err) {}

    private static Result execute(ProcessBuilder builder, String stdin, boolean closeStdin) throws Exception {
        Path out = Files.createTempFile(SCRATCH, "ssh", ".out");
        Path err = Files.createTempFile(SCRATCH, "ssh", ".err");
        Process process = builder.redirectOutput(out.toFile()).redirectError(err.toFile()).start();
        try (OutputStream in = process.getOutputStream()) {
            try {
                in.write(stdin.getBytes(StandardCharsets.UTF_8));
                in.flush();
            } catch (IOException e) {
                // ssh may exit before it has read its input; the exit code says why.
            }
            if (closeStdin) {
                in.close();
            }
            if (!process.waitFor(SSH_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly().waitFor();
                fail("%s should end within %s; stdout: %s; stderr: %s",
                    builder.command(), SSH_TIMEOUT, Files.readString(out), Files.readString(err));
            }
        }
        return new Result(process.exitValue(), Files.readString(out), Files.readString(err));
    }

    /** The trowel CLI as its own process, the way a cultivator runs it. */
    private record Trowel(String server, UUID groveId, Path home, Path bin, Path knownHosts) {

        List<String> argv(String... arguments) {
            List<String> argv = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, org.orchard.trowel.Trowel.class.getName(), "--server", server));
            argv.addAll(List.of(arguments));
            return argv;
        }

        ProcessBuilder process(List<String> argv) {
            ProcessBuilder builder = new ProcessBuilder(argv);
            Map<String, String> env = builder.environment();
            env.put("CLASSPATH", System.getProperty("java.class.path"));
            env.put("PATH", bin + File.pathSeparator + env.get("PATH"));
            env.put("HOME", home.toString());
            env.put("SHELL", "/bin/sh");
            env.remove("SSH_AUTH_SOCK");
            env.remove("ORCHARD_TARGET");
            env.remove("ORCHARD_SERVER_URL");
            return builder;
        }
    }

    private record Ssh(UUID groveId, Path key, List<String> options, String alias) {

        /** Runs {@code command}, sending {@code stdin} and then closing it. */
        Result run(String command, String stdin) throws Exception {
            return execute(new ProcessBuilder(argv("ssh", List.of(), command)), stdin, true);
        }

        Result sftp(Path batch) throws Exception {
            return execute(new ProcessBuilder(argv("sftp", List.of("-b", batch.toString()), null)), "", true);
        }

        /** A session left running; its stderr goes to a file so that it cannot fill a pipe. */
        Process start(List<String> extra, String command) throws IOException {
            return new ProcessBuilder(argv("ssh", extra, command))
                .redirectError(Files.createTempFile(SCRATCH, "ssh", ".err").toFile())
                .start();
        }

        private List<String> argv(String program, List<String> extra, String command) {
            List<String> argv = new ArrayList<>();
            argv.add(program);
            argv.addAll(options);
            argv.addAll(extra);
            argv.add(alias);
            if (command != null) {
                argv.add(command);
            }
            return argv;
        }

    }
}
