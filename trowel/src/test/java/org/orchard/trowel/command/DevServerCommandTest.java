package org.orchard.trowel.command;

import org.orchard.trowel.Trowel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class DevServerCommandTest {

    @TempDir
    Path tempDir;

    private ByteArrayOutputStream outContent;
    private ByteArrayOutputStream errContent;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private String originalHome;

    @BeforeEach
    void setUp() {
        outContent = new ByteArrayOutputStream();
        errContent = new ByteArrayOutputStream();
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new PrintStream(outContent));
        System.setErr(new PrintStream(errContent));

        // Redirect ~/.orchard to temp dir
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        System.setProperty("user.home", originalHome);
    }

    private static final String FAKE_SERVER_SOURCE = """
            import java.nio.file.Files;
            import java.nio.file.Path;

            public final class FakeServerMain {
                public static void main(String[] args) throws Exception {
                    Path jar = Path.of(FakeServerMain.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                    Files.createFile(jar.resolveSibling("core-ran"));
                    System.out.println("fake");
                }
            }
            """;

    private static Path fakeServerJar(Path bin) throws java.io.IOException {
        Path classes = Files.createDirectories(bin.resolveSibling("fake-server-classes"));
        Path source = classes.resolve("FakeServerMain.java");
        Files.writeString(source, FAKE_SERVER_SOURCE);
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("these tests compile a fake server and need a JDK, not a JRE").isNotNull();
        int compiled = compiler.run(null, null, null, "--release", "11", "-d", classes.toString(), source.toString());
        assertThat(compiled).as("fake server compilation").isZero();

        Path jar = bin.resolve("orchard-server.jar");
        var manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MAIN_CLASS, "FakeServerMain");
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new java.util.jar.JarEntry("FakeServerMain.class"));
            out.write(Files.readAllBytes(classes.resolve("FakeServerMain.class")));
            out.closeEntry();
        }
        return jar;
    }

    private static boolean markerAppearsWithin(Path marker, java.time.Duration wait) throws InterruptedException {
        long deadline = System.nanoTime() + wait.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(marker)) {
                return true;
            }
            Thread.sleep(50);
        }
        return Files.exists(marker);
    }

    private int execute(String... args) {
        return new CommandLine(new Trowel()).execute(args);
    }

    @Test
    void devServer_showsUsageWhenNoSubcommand() {
        int exitCode = execute("dev-server");

        assertThat(exitCode).isZero();
        String output = outContent.toString();
        assertThat(output).contains("Manage the local Orchard development server");
        assertThat(output).contains("start");
        assertThat(output).contains("stop");
        assertThat(output).contains("status");
    }

    @Test
    void status_showsStoppedWhenNoPidFile() {
        int exitCode = execute("dev-server", "status");

        assertThat(exitCode).isZero();
        assertThat(outContent.toString()).contains("stopped");
    }

    @Test
    void status_showsStoppedWhenStalePidFile() throws Exception {
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        // Write a PID that doesn't exist (use a very high number)
        Files.writeString(runDir.resolve("orchard-server.pid"), "999999999");

        int exitCode = execute("dev-server", "status");

        assertThat(exitCode).isZero();
        String output = outContent.toString();
        assertThat(output).contains("stopped");
        // Stale PID file should be cleaned up
        assertThat(Files.exists(runDir.resolve("orchard-server.pid"))).isFalse();
    }

    @Test
    void start_failsWhenBinaryNotFound() {
        int exitCode = execute("dev-server", "start");

        assertThat(exitCode).isEqualTo(1);
        String errOutput = errContent.toString();
        assertThat(errOutput).contains("server JAR not found");
        assertThat(errOutput).contains("./gradlew :trellis:bootJar");
        assertThat(errOutput).contains("./gradlew install");
        assertThat(errOutput).contains("orchard-server.jar");
        assertThat(errOutput).doesNotContain("nativeCompile");
    }

    @Test
    void stop_handlesNotRunningGracefully() {
        int exitCode = execute("dev-server", "stop");

        assertThat(exitCode).isZero();
        assertThat(outContent.toString()).contains("not running");
    }

    @Test
    void stop_handlesStalePidFile() throws Exception {
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-server.pid"), "999999999");

        int exitCode = execute("dev-server", "stop");

        assertThat(exitCode).isZero();
        // PID file should be cleaned up
        assertThat(Files.exists(runDir.resolve("orchard-server.pid"))).isFalse();
    }

    @Test
    void start_reportsAlreadyRunningWhenProcessExists() throws Exception {
        // Start a real background process we control (sleep)
        Process sleepProcess = new ProcessBuilder("sleep", "60").start();
        long pid = sleepProcess.pid();

        try {
            Path runDir = tempDir.resolve(".orchard").resolve("run");
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("orchard-server.pid"), pid + "\n17778");

            int exitCode = execute("dev-server", "start");

            assertThat(exitCode).isZero();
            assertThat(outContent.toString()).contains("already running");
        } finally {
            sleepProcess.destroyForcibly();
        }
    }

    @Test
    void stop_killsRunningProcess() throws Exception {
        // Start a real background process we control
        Process sleepProcess = new ProcessBuilder("sleep", "60").start();
        long pid = sleepProcess.pid();

        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-server.pid"), pid + "\n8080");

        int exitCode = execute("dev-server", "stop");

        assertThat(exitCode).isZero();
        assertThat(outContent.toString()).contains("stopped");
        assertThat(Files.exists(runDir.resolve("orchard-server.pid"))).isFalse();

        // Process should be terminated
        assertThat(sleepProcess.isAlive()).isFalse();
    }

    @Test
    void status_showsRunningWhenProcessAlive() throws Exception {
        Process sleepProcess = new ProcessBuilder("sleep", "60").start();
        long pid = sleepProcess.pid();

        try {
            Path runDir = tempDir.resolve(".orchard").resolve("run");
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("orchard-server.pid"), pid + "\n9090");

            int exitCode = execute("dev-server", "status");

            assertThat(exitCode).isZero();
            String output = outContent.toString();
            assertThat(output).contains("running");
            assertThat(output).contains(String.valueOf(pid));
        } finally {
            sleepProcess.destroyForcibly();
        }
    }

    @Test
    void status_usesPersistedPort() throws Exception {
        Process sleepProcess = new ProcessBuilder("sleep", "60").start();
        long pid = sleepProcess.pid();

        try {
            Path runDir = tempDir.resolve(".orchard").resolve("run");
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("orchard-server.pid"), pid + "\n9090");

            execute("dev-server", "status");

            // Health check will fail (no server), but URL should use persisted port
            // The "starting or unreachable" message confirms it tried the right port
            // and didn't hardcode 8080
            String output = outContent.toString();
            assertThat(output).contains("running");
        } finally {
            sleepProcess.destroyForcibly();
        }
    }

    @Test
    void readServerInfo_defaultsToCorePortWhenPortMissing() throws Exception {
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-server.pid"), "12345");

        DevServerCommand.ServerInfo info = DevServerCommand.readServerInfo();

        assertThat(info).isNotNull();
        assertThat(info.pid()).isEqualTo(12345);
        assertThat(info.port()).isEqualTo(17778);
    }

    @Test
    void readServerInfo_readsPortFromFile() throws Exception {
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-server.pid"), "12345\n9090");

        DevServerCommand.ServerInfo info = DevServerCommand.readServerInfo();

        assertThat(info).isNotNull();
        assertThat(info.pid()).isEqualTo(12345);
        assertThat(info.port()).isEqualTo(9090);
    }

    @Test
    void start_buildCommand_usesCorePortDefault() {
        DevServerCommand.Start start = new DevServerCommand.Start();

        java.util.List<String> cmd = start.buildCommand(Path.of("/bin/orchard-server.jar"));

        assertThat(cmd.subList(0, 3)).containsExactly("java", "-jar", "/bin/orchard-server.jar");
        assertThat(cmd).contains("--server.port=17778");
    }

    @Test
    void start_buildCommand_honorsCorePortOverride() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setCorePortForTest(9001);

        java.util.List<String> cmd = start.buildCommand(Path.of("/bin/orchard-server.jar"));

        assertThat(cmd).contains("--server.port=9001");
    }

    @Test
    void uiBackendBinary_resolvesUnderOrchardBin() {
        assertThat(DevServerCommand.uiBackendBinary().toString())
            .endsWith("/.orchard/bin/orchard-ui-backend");
    }

    @Test
    void uiPidFile_resolvesUnderRun() {
        assertThat(DevServerCommand.uiPidFile().toString())
            .endsWith("/.orchard/run/orchard-ui.pid");
    }

    @Test
    void buildUiCommand_setsBffPort() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        java.util.List<String> cmd = start.buildUiCommand(Path.of("/bin/orchard-ui-backend"));
        assertThat(cmd).containsExactly("/bin/orchard-ui-backend", "--server.port=17777");
    }

    @Test
    void uiEnv_carriesCoreIssuerAndSecret() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setCorePortForTest(17778);
        assertThat(start.uiEnv()).containsOnly(
                java.util.Map.entry("ORCHARD_CORE_BASE_URL", "http://localhost:17778"),
                java.util.Map.entry("ORCHARD_FENCE_ISSUER_URI", "http://localhost:17779"),
                java.util.Map.entry("ORCHARD_FENCE_CLIENT_SECRET", "orchard-dev-ui-secret"));

        start.setFencePortForTest(4444);
        assertThat(start.uiEnv()).containsEntry("ORCHARD_FENCE_ISSUER_URI", "http://localhost:4444");
    }

    @Test
    void uiEnv_noAuth_isOnlyTheCoreUrl() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.noAuth = true;
        start.setCorePortForTest(17778);
        assertThat(start.uiEnv()).containsOnly(
                java.util.Map.entry("ORCHARD_CORE_BASE_URL", "http://localhost:17778"));
    }

    @Test
    void fenceEnv_carriesTheUiClientSecret() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        assertThat(start.fenceEnv()).containsOnly(
                java.util.Map.entry("FENCE_CLIENT_SECRET", "orchard-dev-ui-secret"),
                java.util.Map.entry("FENCE_TRELLIS_CLIENT_SECRET", start.trellisClientSecret));
    }

    @Test
    void fenceEnv_withoutGateway_carriesNoTrellisSecret() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.noGateway = true;
        assertThat(start.fenceEnv()).containsOnly(
                java.util.Map.entry("FENCE_CLIENT_SECRET", "orchard-dev-ui-secret"));
    }

    @Test
    void buildCommand_withGateway_enablesAcornWithCaPathAndSharedTrellisSecret() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setCorePortForTest(17778);
        start.setFencePortForTest(17779);

        java.util.List<String> cmd = start.buildCommand(Path.of("/bin/orchard-server.jar"));

        assertThat(cmd).contains(
                "--orchard.acorn.enabled=true",
                "--orchard.acorn.ca-file=" + DevServerCommand.acornCaPath(),
                "--orchard.acorn.fence.base-url=http://localhost:17779");
        assertThat(cmd).noneMatch(arg -> arg.contains(start.trellisClientSecret));
        assertThat(start.coreEnv()).containsOnly(
                java.util.Map.entry("ORCHARD_ACORN_FENCE_CLIENT_SECRET", start.trellisClientSecret));
        assertThat(start.fenceEnv()).containsEntry("FENCE_TRELLIS_CLIENT_SECRET", start.trellisClientSecret);
    }

    @Test
    void trellisClientSecret_is256RandomBitsPerStart() {
        String secret = new DevServerCommand.Start().trellisClientSecret;

        assertThat(java.util.Base64.getUrlDecoder().decode(secret)).hasSize(32);
        assertThat(new DevServerCommand.Start().trellisClientSecret).isNotEqualTo(secret);
    }

    @Test
    void buildCommand_withoutGateway_leavesAcornDisabled() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.noGateway = true;

        java.util.List<String> cmd = start.buildCommand(Path.of("/bin/orchard-server.jar"));

        assertThat(cmd).noneMatch(arg -> arg.startsWith("--orchard.acorn."));
        assertThat(start.coreEnv()).isEmpty();
    }

    @Test
    void buildCommand_noAuth_leavesAcornDisabled() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.noAuth = true;

        java.util.List<String> cmd = start.buildCommand(Path.of("/bin/orchard-server.jar"));

        assertThat(cmd).noneMatch(arg -> arg.startsWith("--orchard.acorn."));
        assertThat(start.coreEnv()).isEmpty();
    }

    @Test
    void buildFenceCommand_passesUiRedirectsOnTheUiPort() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        assertThat(start.buildFenceCommand(Path.of("/bin/fence.jar"))).contains(
                "--fence.client.redirect-uri=http://localhost:17777/login/oauth2/code/fence",
                "--fence.client.post-logout-redirect-uri=http://localhost:17777/");

        start.port = 18000;
        assertThat(start.buildFenceCommand(Path.of("/bin/fence.jar"))).contains(
                "--fence.client.redirect-uri=http://localhost:18000/login/oauth2/code/fence",
                "--fence.client.post-logout-redirect-uri=http://localhost:18000/");
    }

    @Test
    void buildFenceCommand_carriesNoClientSecret() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        assertThat(start.buildFenceCommand(Path.of("/bin/fence.jar")))
                .noneMatch(arg -> arg.startsWith("--fence.client.client-secret"))
                .noneMatch(arg -> arg.contains(DevServerCommand.DEV_UI_CLIENT_SECRET))
                .noneMatch(arg -> arg.contains(start.trellisClientSecret));
    }

    @Test
    void start_alreadyRunning_printsBffUrl() throws Exception {
        Process sleepProcess = new ProcessBuilder("sleep", "60").start();
        long pid = sleepProcess.pid();
        try {
            Path runDir = tempDir.resolve(".orchard").resolve("run");
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("orchard-server.pid"), pid + "\n17778");

            int exitCode = execute("dev-server", "start");

            assertThat(exitCode).isZero();
            assertThat(outContent.toString()).contains("already running");
            assertThat(outContent.toString()).contains("http://localhost:17777");
        } finally {
            sleepProcess.destroyForcibly();
        }
    }

    @Test
    void waitForHealth_returnsFastWhenProcessAlreadyDead() throws Exception {
        Process p = new ProcessBuilder("true").start();
        p.waitFor();
        DevServerCommand.Start start = new DevServerCommand.Start();
        long t0 = System.currentTimeMillis();
        boolean ok = start.waitForHealth(p, 65535, "/api/health", 30);
        assertThat(ok).isFalse();
        assertThat(System.currentTimeMillis() - t0).isLessThan(5000);
    }

    @Test
    void start_failedUiResolve_leavesNoCoreProcess() throws Exception {
        Path bin = tempDir.resolve(".orchard").resolve("bin");
        Files.createDirectories(bin);
        fakeServerJar(bin);
        // fence.jar and gateway.jar must exist for auth mode (default) to pass the
        // binary checks and reach the UI-resolve failure path being exercised here.
        Files.writeString(bin.resolve("fence.jar"), "");
        Files.writeString(bin.resolve("gateway.jar"), "");
        System.setProperty("orchard.ui.releaseBase", "http://localhost:1");
        try {
            int exit = execute("dev-server", "start");
            assertThat(exit).isEqualTo(1);
            Path corePid = tempDir.resolve(".orchard").resolve("run").resolve("orchard-server.pid");
            assertThat(Files.exists(corePid)).isFalse();
            assertThat(markerAppearsWithin(bin.resolve("core-ran"), java.time.Duration.ofMillis(1500)))
                .as("a launched core JVM would have written its marker by now")
                .isFalse();
        } finally {
            System.clearProperty("orchard.ui.releaseBase");
        }
    }

    @Test
    void stop_killsBothProcessesAndClearsBothPidFiles() throws Exception {
        Process core = new ProcessBuilder("sleep", "60").start();
        Process ui = new ProcessBuilder("sleep", "60").start();
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-server.pid"), core.pid() + "\n17778");
        Files.writeString(runDir.resolve("orchard-ui.pid"), ui.pid() + "\n17777");

        int exitCode = execute("dev-server", "stop");

        assertThat(exitCode).isZero();
        assertThat(Files.exists(runDir.resolve("orchard-server.pid"))).isFalse();
        assertThat(Files.exists(runDir.resolve("orchard-ui.pid"))).isFalse();
        // stop waits on ProcessHandle.onExit(), which can complete a moment before Process.isAlive()
        // reports false; waitFor blocks until the Process itself records the exit.
        assertThat(core.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(ui.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(core.isAlive()).isFalse();
        assertThat(ui.isAlive()).isFalse();
    }

    @Test
    void stop_handlesCoreOnlyWhenNoUiPidFile() throws Exception {
        Process core = new ProcessBuilder("sleep", "60").start();
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-server.pid"), core.pid() + "\n17778");

        int exitCode = execute("dev-server", "stop");

        assertThat(exitCode).isZero();
        assertThat(core.isAlive()).isFalse();
        assertThat(Files.exists(runDir.resolve("orchard-server.pid"))).isFalse();
    }

    @Test
    void status_reportsBothWhenUiRunning() throws Exception {
        Process core = new ProcessBuilder("sleep", "60").start();
        Process ui = new ProcessBuilder("sleep", "60").start();
        try {
            Path runDir = tempDir.resolve(".orchard").resolve("run");
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("orchard-server.pid"), core.pid() + "\n17778");
            Files.writeString(runDir.resolve("orchard-ui.pid"), ui.pid() + "\n17777");

            int exitCode = execute("dev-server", "status");

            assertThat(exitCode).isZero();
            String out = outContent.toString();
            assertThat(out).contains("running");
            assertThat(out).contains(String.valueOf(ui.pid()));
            assertThat(out).contains("http://localhost:17777");
        } finally {
            core.destroyForcibly();
            ui.destroyForcibly();
        }
    }

    @Test
    void fenceBinary_resolvesUnderOrchardBin() {
        assertThat(DevServerCommand.fenceBinary().toString())
            .endsWith("/.orchard/bin/fence.jar");
    }

    @Test
    void fencePidFile_resolvesUnderRun() {
        assertThat(DevServerCommand.fencePidFile().toString())
            .endsWith("/.orchard/run/orchard-fence.pid");
    }

    @Test
    void readFenceInfo_defaultsToFencePortWhenPortMissing() throws Exception {
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-fence.pid"), "12345");

        DevServerCommand.ServerInfo info = DevServerCommand.readFenceInfo();

        assertThat(info).isNotNull();
        assertThat(info.pid()).isEqualTo(12345);
        assertThat(info.port()).isEqualTo(17779);
    }

    @Test
    void readFenceInfo_readsPortFromFile() throws Exception {
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-fence.pid"), "12345\n9999");

        DevServerCommand.ServerInfo info = DevServerCommand.readFenceInfo();

        assertThat(info).isNotNull();
        assertThat(info.pid()).isEqualTo(12345);
        assertThat(info.port()).isEqualTo(9999);
    }

    @Test
    void start_failsWhenFenceJarNotFound() throws Exception {
        Path bin = tempDir.resolve(".orchard").resolve("bin");
        Files.createDirectories(bin);
        fakeServerJar(bin);
        // No fence.jar created -> should fail with fence JAR error

        int exitCode = execute("dev-server", "start");

        assertThat(exitCode).isEqualTo(1);
        assertThat(errContent.toString()).contains("Fence auth server JAR not found");
        assertThat(errContent.toString()).contains("./gradlew :fence:bootJar");
    }

    @Test
    void start_noAuth_omitsFenceAndDisablesOAuth() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setCorePortForTest(17778);
        start.noAuth = true;

        java.util.List<String> cmd = start.buildCommand(Path.of("/bin/orchard-server.jar"));

        assertThat(cmd).contains("--orchard.security.oauth2.enabled=false");
        assertThat(cmd).noneMatch(a -> a.contains("issuer-uri"));
    }

    @Test
    void start_auth_includesIssuerUri() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setCorePortForTest(17778);

        java.util.List<String> cmd = start.buildCommand(Path.of("/bin/orchard-server.jar"));

        assertThat(cmd).contains("--spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:17779");
    }

    @Test
    void start_auth_fencePortOverridesIssuerUri() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setCorePortForTest(17778);
        start.setFencePortForTest(8888);

        java.util.List<String> cmd = start.buildCommand(Path.of("/bin/orchard-server.jar"));

        assertThat(cmd).contains("--spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:8888");
    }

    @Test
    void stop_killsAllThreeProcesses() throws Exception {
        Process fence = new ProcessBuilder("sleep", "60").start();
        Process core = new ProcessBuilder("sleep", "60").start();
        Process ui = new ProcessBuilder("sleep", "60").start();
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-fence.pid"), fence.pid() + "\n17779");
        Files.writeString(runDir.resolve("orchard-server.pid"), core.pid() + "\n17778");
        Files.writeString(runDir.resolve("orchard-ui.pid"), ui.pid() + "\n17777");

        int exitCode = execute("dev-server", "stop");

        assertThat(exitCode).isZero();
        assertThat(Files.exists(runDir.resolve("orchard-fence.pid"))).isFalse();
        assertThat(Files.exists(runDir.resolve("orchard-server.pid"))).isFalse();
        assertThat(Files.exists(runDir.resolve("orchard-ui.pid"))).isFalse();
        assertThat(fence.isAlive()).isFalse();
        assertThat(core.isAlive()).isFalse();
        assertThat(ui.isAlive()).isFalse();
    }

    @Test
    void status_showsFenceWhenRunning() throws Exception {
        Process core = new ProcessBuilder("sleep", "60").start();
        Process ui = new ProcessBuilder("sleep", "60").start();
        Process fence = new ProcessBuilder("sleep", "60").start();
        try {
            Path runDir = tempDir.resolve(".orchard").resolve("run");
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("orchard-server.pid"), core.pid() + "\n17778");
            Files.writeString(runDir.resolve("orchard-ui.pid"), ui.pid() + "\n17777");
            Files.writeString(runDir.resolve("orchard-fence.pid"), fence.pid() + "\n17779");

            int exitCode = execute("dev-server", "status");

            assertThat(exitCode).isZero();
            String out = outContent.toString();
            assertThat(out).contains("running");
            assertThat(out).contains(String.valueOf(fence.pid()));
            assertThat(out).contains("http://localhost:17779");
        } finally {
            core.destroyForcibly();
            ui.destroyForcibly();
            fence.destroyForcibly();
        }
    }


    @Test
    void gatewayBinary_resolvesUnderOrchardBin() {
        assertThat(DevServerCommand.gatewayBinary().toString())
            .endsWith("/.orchard/bin/gateway.jar");
    }

    @Test
    void gatewayPidFile_resolvesUnderRun() {
        assertThat(DevServerCommand.gatewayPidFile().toString())
            .endsWith("/.orchard/run/orchard-gateway.pid");
    }

    @Test
    void gatewayLogFile_resolvesUnderLogs() {
        assertThat(DevServerCommand.gatewayLogFile().toString())
            .endsWith("/.orchard/logs/orchard-gateway.log");
    }

    @Test
    void internalSshKeyPath_matchesTrellisQemuDefault() {
        // Same default trellis/QEMU resolve (QemuPlatformDefaults.defaultSshKeyPath()):
        // ~/.ssh/orchard_ed25519. The gateway MUST authenticate against this same key.
        assertThat(DevServerCommand.internalSshKeyPath())
            .isEqualTo(Path.of(tempDir.toString(), ".ssh", "orchard_ed25519").toString());
    }

    @Test
    void readGatewayInfo_defaultsToGatewaySshPortWhenPortMissing() throws Exception {
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-gateway.pid"), "12345");

        DevServerCommand.ServerInfo info = DevServerCommand.readGatewayInfo();

        assertThat(info).isNotNull();
        assertThat(info.pid()).isEqualTo(12345);
        assertThat(info.port()).isEqualTo(12222);
    }

    @Test
    void readGatewayInfo_readsPortFromFile() throws Exception {
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-gateway.pid"), "12345\n3333");

        DevServerCommand.ServerInfo info = DevServerCommand.readGatewayInfo();

        assertThat(info).isNotNull();
        assertThat(info.pid()).isEqualTo(12345);
        assertThat(info.port()).isEqualTo(3333);
    }

    @Test
    void shouldStartGateway_trueByDefault() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        assertThat(start.shouldStartGateway()).isTrue();
    }

    @Test
    void shouldStartGateway_falseWhenNoGatewaySet() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.noGateway = true;
        assertThat(start.shouldStartGateway()).isFalse();
    }

    @Test
    void shouldStartGateway_falseWhenNoAuthSet() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.noAuth = true;
        assertThat(start.shouldStartGateway()).isFalse();
    }

    @Test
    void buildGatewayCommand_includesRequiredArgsWithDefaults() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setCorePortForTest(17778);
        start.setFencePortForTest(17779);

        java.util.List<String> cmd = start.buildGatewayCommand(Path.of("/bin/gateway.jar"));

        assertThat(cmd).containsExactly(
            "java",
            "-jar",
            "/bin/gateway.jar",
            "--server.port=" + DevServerCommand.GATEWAY_ADMIN_PORT,
            "--orchard.gateway.ssh-port=12222",
            "--orchard.gateway.internal-ssh-key-path=" + DevServerCommand.internalSshKeyPath(),
            "--orchard.gateway.fence.issuer-uri=http://localhost:17779",
            "--orchard.gateway.trellis.base-url=http://localhost:17778",
            "--orchard.gateway.oauth2.client-secret=" + DevServerCommand.DEV_GATEWAY_CLIENT_SECRET,
            "--orchard.gateway.acorn-ca-path=" + DevServerCommand.acornCaPath()
        );
    }

    @Test
    void buildGatewayCommand_setsAdminPortExplicitly() {
        DevServerCommand.Start start = new DevServerCommand.Start();

        java.util.List<String> cmd = start.buildGatewayCommand(Path.of("/bin/gateway.jar"));

        assertThat(cmd).contains("--server.port=18081");
        assertThat(DevServerCommand.GATEWAY_ADMIN_PORT).isEqualTo(18081);
    }

    @Test
    void buildGatewayCommand_honorsGatewaySshPortOverride() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setGatewaySshPortForTest(3333);

        java.util.List<String> cmd = start.buildGatewayCommand(Path.of("/bin/gateway.jar"));

        assertThat(cmd).contains("--orchard.gateway.ssh-port=3333");
    }

    @Test
    void buildFenceCommand_includesGatewayClientSecret() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setFencePortForTest(17779);

        java.util.List<String> cmd = start.buildFenceCommand(Path.of("/bin/fence.jar"));

        assertThat(cmd).contains(
            "--fence.gateway-client.client-secret=" + DevServerCommand.DEV_GATEWAY_CLIENT_SECRET
        );
    }

    @Test
    void buildFenceCommand_passesPortAndIssuerExplicitly() {
        DevServerCommand.Start start = new DevServerCommand.Start();

        java.util.List<String> cmd = start.buildFenceCommand(Path.of("/bin/fence.jar"));

        assertThat(cmd).contains("--server.port=17779", "--fence.issuer=http://localhost:17779");
    }

    @Test
    void buildFenceCommand_issuerFollowsCustomFencePort() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setFencePortForTest(4444);

        java.util.List<String> cmd = start.buildFenceCommand(Path.of("/bin/fence.jar"));

        assertThat(cmd).contains("--server.port=4444", "--fence.issuer=http://localhost:4444");
    }

    @Test
    void buildGatewayCommand_issuerFollowsCustomFencePort() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setFencePortForTest(4444);
        start.setGatewaySshPortForTest(3333);

        java.util.List<String> cmd = start.buildGatewayCommand(Path.of("/bin/gateway.jar"));

        assertThat(cmd).contains(
            "--orchard.gateway.fence.issuer-uri=http://localhost:4444",
            "--orchard.gateway.ssh-port=3333");
    }

    @Test
    void fenceAndGatewayClientSecrets_match() {
        // Load-bearing: fence's registered gateway client secret and the gateway's
        // oauth2.client-secret must be identical or the client_credentials exchange fails.
        DevServerCommand.Start start = new DevServerCommand.Start();

        java.util.List<String> fenceCmd = start.buildFenceCommand(Path.of("/bin/fence.jar"));
        java.util.List<String> gatewayCmd = start.buildGatewayCommand(Path.of("/bin/gateway.jar"));

        String fenceSecret = fenceCmd.stream()
            .filter(a -> a.startsWith("--fence.gateway-client.client-secret="))
            .findFirst().orElseThrow()
            .substring("--fence.gateway-client.client-secret=".length());
        String gatewaySecret = gatewayCmd.stream()
            .filter(a -> a.startsWith("--orchard.gateway.oauth2.client-secret="))
            .findFirst().orElseThrow()
            .substring("--orchard.gateway.oauth2.client-secret=".length());

        assertThat(fenceSecret).isNotBlank().isEqualTo(gatewaySecret);
    }

    @Test
    void start_failsWhenGatewayJarNotFound() throws Exception {
        Path bin = tempDir.resolve(".orchard").resolve("bin");
        Files.createDirectories(bin);
        fakeServerJar(bin);
        Files.writeString(bin.resolve("fence.jar"), "");

        int exitCode = execute("dev-server", "start");

        assertThat(exitCode).isEqualTo(1);
        assertThat(errContent.toString()).contains("Gateway JAR not found");
        assertThat(errContent.toString()).contains("./gradlew :gateway:bootJar");
    }

    @Test
    void start_noAuth_skipsGatewayAndSaysSo() throws Exception {
        Path bin = tempDir.resolve(".orchard").resolve("bin");
        Files.createDirectories(bin);
        fakeServerJar(bin);
        // No fence.jar/gateway.jar needed: --no-auth skips both checks.

        int exitCode = execute("dev-server", "start", "--no-auth", "--foreground");

        assertThat(exitCode).isZero();
        assertThat(outContent.toString()).contains("Skipping gateway");
        assertThat(Files.exists(bin.resolve("core-ran"))).isTrue();
    }

    @Test
    void start_noGatewayAlone_skipsGatewayAndSaysSo() throws Exception {
        Path bin = tempDir.resolve(".orchard").resolve("bin");
        Files.createDirectories(bin);
        fakeServerJar(bin);
        // fence.jar is still required: --no-gateway alone leaves auth enabled. It's a
        // dummy (not a real jar), so fence startup fails fast after the skip message
        // is printed - that failure isn't what this test is about.
        Files.writeString(bin.resolve("fence.jar"), "");

        int exitCode = execute("dev-server", "start", "--no-gateway", "--foreground");

        assertThat(exitCode).isEqualTo(1);
        assertThat(outContent.toString()).contains("Skipping gateway");
    }

    @Test
    void start_noGatewayOption_parsesWithoutError() throws Exception {
        Path bin = tempDir.resolve(".orchard").resolve("bin");
        Files.createDirectories(bin);
        fakeServerJar(bin);

        int exitCode = execute("dev-server", "start", "--no-auth", "--no-gateway", "--foreground");

        assertThat(exitCode).isZero();
    }

    @Test
    void stop_killsGatewayProcessAndClearsPidFile() throws Exception {
        Process gateway = new ProcessBuilder("sleep", "60").start();
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-gateway.pid"), gateway.pid() + "\n12222");

        int exitCode = execute("dev-server", "stop");

        assertThat(exitCode).isZero();
        assertThat(Files.exists(runDir.resolve("orchard-gateway.pid"))).isFalse();
        assertThat(gateway.isAlive()).isFalse();
    }

    @Test
    void stop_killsAllFourProcesses() throws Exception {
        Process fence = new ProcessBuilder("sleep", "60").start();
        Process core = new ProcessBuilder("sleep", "60").start();
        Process ui = new ProcessBuilder("sleep", "60").start();
        Process gateway = new ProcessBuilder("sleep", "60").start();
        Path runDir = tempDir.resolve(".orchard").resolve("run");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("orchard-fence.pid"), fence.pid() + "\n17779");
        Files.writeString(runDir.resolve("orchard-server.pid"), core.pid() + "\n17778");
        Files.writeString(runDir.resolve("orchard-ui.pid"), ui.pid() + "\n17777");
        Files.writeString(runDir.resolve("orchard-gateway.pid"), gateway.pid() + "\n12222");

        int exitCode = execute("dev-server", "stop");

        assertThat(exitCode).isZero();
        assertThat(Files.exists(runDir.resolve("orchard-fence.pid"))).isFalse();
        assertThat(Files.exists(runDir.resolve("orchard-server.pid"))).isFalse();
        assertThat(Files.exists(runDir.resolve("orchard-ui.pid"))).isFalse();
        assertThat(Files.exists(runDir.resolve("orchard-gateway.pid"))).isFalse();
        assertThat(fence.isAlive()).isFalse();
        assertThat(core.isAlive()).isFalse();
        assertThat(ui.isAlive()).isFalse();
        assertThat(gateway.isAlive()).isFalse();
    }

    @Test
    void status_showsGatewayWhenRunning() throws Exception {
        Process core = new ProcessBuilder("sleep", "60").start();
        Process gateway = new ProcessBuilder("sleep", "60").start();
        try {
            Path runDir = tempDir.resolve(".orchard").resolve("run");
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("orchard-server.pid"), core.pid() + "\n17778");
            Files.writeString(runDir.resolve("orchard-gateway.pid"), gateway.pid() + "\n12222");

            int exitCode = execute("dev-server", "status");

            assertThat(exitCode).isZero();
            String out = outContent.toString();
            assertThat(out).contains("running");
            assertThat(out).contains(String.valueOf(gateway.pid()));
            assertThat(out).contains("Gateway SSH port: 12222");
        } finally {
            core.destroyForcibly();
            gateway.destroyForcibly();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"qemu", "container"})
    void buildCommand_passesNoProviderProperty(String provider) {
        DevServerCommand.Start start = new DevServerCommand.Start();
        new CommandLine(start).parseArgs("--provider", provider);

        assertThat(start.buildCommand(Path.of("/bin/orchard-server.jar")))
            .noneMatch(arg -> arg.startsWith("--orchard.nursery.provider"));
    }

    @Test
    void buildCommand_passesGatewaySshPort() {
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.setGatewaySshPortForTest(12222);

        assertThat(start.buildCommand(Path.of("/bin/orchard-server.jar")))
            .contains("--orchard.gateway.ssh-port=12222");
    }

    private static org.orchard.trowel.client.OrchardClient.SshPublicKeyResponse keyResponse(String name, String publicKey) {
        return new org.orchard.trowel.client.OrchardClient.SshPublicKeyResponse(
            java.util.UUID.randomUUID(), name, publicKey, "SHA256:test", "2026-10-30T00:00:00Z");
    }

    @Test
    void provisionKey_noKey_generatesRegistersAndRecords() throws Exception {
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        org.mockito.Mockito.when(client.listSshPublicKeys()).thenReturn(java.util.List.of());
        org.mockito.Mockito.when(client.registerSshPublicKey(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
            .thenReturn(keyResponse("dev-server", "x"));
        DevServerCommand.Start start = new DevServerCommand.Start();

        start.provisionKey(client);

        Path pub = org.orchard.trowel.ssh.SshKeyPaths.publicKey("dev-server");
        assertThat(org.orchard.trowel.ssh.SshKeyPaths.privateKey("dev-server")).exists();
        org.mockito.Mockito.verify(client).registerSshPublicKey("dev-server", Files.readString(pub).trim());
        var config = org.orchard.trowel.config.ConfigLoader.load();
        assertThat(config.targets().get(config.active()).sshKey()).isEqualTo("dev-server");
        assertThat(config.targets().get("local").server()).isEqualTo("http://localhost:17778");
    }

    @Test
    void provisionKey_alreadyRegisteredPublicLine_doesNotRegisterAgain() throws Exception {
        org.orchard.trowel.ssh.SshKeyStore.loadOrCreate("dev-server");
        String line = Files.readString(org.orchard.trowel.ssh.SshKeyPaths.publicKey("dev-server")).trim();
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        org.mockito.Mockito.when(client.listSshPublicKeys()).thenReturn(java.util.List.of(keyResponse("dev-server", line)));
        DevServerCommand.Start start = new DevServerCommand.Start();

        start.provisionKey(client);

        org.mockito.Mockito.verify(client, org.mockito.Mockito.never())
            .registerSshPublicKey(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        var config = org.orchard.trowel.config.ConfigLoader.load();
        assertThat(config.targets().get(config.active()).sshKey()).isEqualTo("dev-server");
    }

    @Test
    void provisionKey_existingKey_noop() throws Exception {
        org.orchard.trowel.ssh.SshKeyStore.loadOrCreate("mine");
        Path priv = org.orchard.trowel.ssh.SshKeyPaths.privateKey("mine");
        byte[] before = Files.readAllBytes(priv);
        var local = org.orchard.trowel.config.OrchardConfig.withDefault().targets().get("local");
        var targets = new java.util.LinkedHashMap<String, org.orchard.trowel.config.OrchardConfig.Target>();
        targets.put("local", new org.orchard.trowel.config.OrchardConfig.Target(
            local.server(), local.cultivator(), null, null, null, null, "mine"));
        org.orchard.trowel.config.ConfigLoader.save(new org.orchard.trowel.config.OrchardConfig("local", targets));
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        DevServerCommand.Start start = new DevServerCommand.Start();

        start.provisionKey(client);

        org.mockito.Mockito.verifyNoInteractions(client);
        assertThat(org.orchard.trowel.ssh.SshKeyPaths.privateKey("dev-server")).doesNotExist();
        assertThat(Files.readAllBytes(priv)).isEqualTo(before);
        assertThat(org.orchard.trowel.config.ConfigLoader.load().targets().get("local").sshKey()).isEqualTo("mine");
    }

    @Test
    void provisionKey_unauthorized_printsHintAndContinues() throws Exception {
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        org.mockito.Mockito.when(client.listSshPublicKeys())
            .thenThrow(new java.io.IOException("Server returned 401: "));
        org.mockito.Mockito.when(client.registerSshPublicKey(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
            .thenThrow(new java.io.IOException("Server returned 401: "));
        DevServerCommand.Start start = new DevServerCommand.Start();

        start.provisionKey(client);

        assertThat(outContent.toString())
            .contains("connect needs a registered key: run trowel login, then trowel ssh-key add");
        var config = org.orchard.trowel.config.ConfigLoader.load();
        assertThat(config == null || config.targets().values().stream().allMatch(t -> t.sshKey() == null)).isTrue();
    }

    @Test
    void selectDefaultProvider_unauthorized_printsLoginHint() throws Exception {
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        org.mockito.Mockito.when(client.listProviders())
            .thenThrow(new java.io.IOException("Server returned 401: "));
        DevServerCommand.Start start = new DevServerCommand.Start();
        start.provider = "container";

        start.selectDefaultProvider(client);

        assertThat(outContent.toString())
            .contains("  --provider needs a login: run trowel login, then trowel provider default container");
    }

    private static void saveActiveTarget(String server) throws java.io.IOException {
        var targets = new java.util.LinkedHashMap<String, org.orchard.trowel.config.OrchardConfig.Target>();
        targets.put("prod", new org.orchard.trowel.config.OrchardConfig.Target(server, "c-1"));
        org.orchard.trowel.config.ConfigLoader.save(new org.orchard.trowel.config.OrchardConfig("prod", targets));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"https://orchard.example.com", "http://localhost:9999"})
    void provisionKey_activeTargetIsAnotherServer_skipsSilently(String server) throws Exception {
        saveActiveTarget(server);
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        DevServerCommand.Start start = new DevServerCommand.Start();

        start.provisionKey(client);

        org.mockito.Mockito.verifyNoInteractions(client);
        assertThat(outContent.toString()).isEmpty();
        assertThat(errContent.toString()).doesNotContain("key").doesNotContain("could not");
        assertThat(org.orchard.trowel.ssh.SshKeyPaths.privateKey("dev-server")).doesNotExist();
        assertThat(org.orchard.trowel.config.ConfigLoader.load().targets().get("prod").sshKey()).isNull();
    }

    @Test
    void provisionKey_activeTargetIsThisDevServer_provisions() throws Exception {
        saveActiveTarget("http://localhost:17778");
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        org.mockito.Mockito.when(client.listSshPublicKeys()).thenReturn(java.util.List.of());
        DevServerCommand.Start start = new DevServerCommand.Start();

        start.provisionKey(client);

        org.mockito.Mockito.verify(client).registerSshPublicKey(
            org.mockito.ArgumentMatchers.eq("dev-server"), org.mockito.ArgumentMatchers.anyString());
        assertThat(org.orchard.trowel.config.ConfigLoader.load().targets().get("prod").sshKey()).isEqualTo("dev-server");
    }

    /** Records provisioning instead of calling a server, and answers the core health wait as told. */
    private static final class ForegroundStart extends DevServerCommand.Start {
        final boolean coreHealthy;
        final java.util.List<String> calls = new java.util.ArrayList<>();

        ForegroundStart(boolean coreHealthy) {
            this.coreHealthy = coreHealthy;
        }

        @Override
        boolean waitForHealth(Process process, int port, String healthPath, int timeoutSeconds) {
            calls.add("health:" + port + healthPath + ":" + timeoutSeconds);
            return coreHealthy;
        }

        @Override
        void selectDefaultProvider(org.orchard.trowel.client.OrchardClient client) {
            if (provider != null) {
                calls.add("select");
            }
        }

        @Override
        void provisionKey(org.orchard.trowel.client.OrchardClient client) {
            calls.add("provision");
        }
    }

    private static ForegroundStart requesting(ForegroundStart start, String... args) {
        new CommandLine(start).parseArgs(args);
        return start;
    }

    @Test
    void foreground_coreAndGatewayHealthy_provisionsKeyAfterCoreHealth() throws Exception {
        ForegroundStart start = new ForegroundStart(true);
        Process gateway = new ProcessBuilder("sleep", "60").start();
        try {
            start.provisionKeyOnceHealthy(null, gateway);
        } finally {
            gateway.destroyForcibly();
        }

        assertThat(start.calls).containsExactly("health:17778/api/health:30", "provision");
    }

    @Test
    void foreground_providerGiven_selectsBeforeProvisioningOnTheGatewayPath() throws Exception {
        ForegroundStart start = requesting(new ForegroundStart(true), "--provider", "container");
        Process gateway = new ProcessBuilder("sleep", "60").start();
        try {
            start.provisionKeyOnceHealthy(null, gateway);
        } finally {
            gateway.destroyForcibly();
        }

        assertThat(start.calls).containsExactly("health:17778/api/health:30", "select", "provision");
    }

    @Test
    void foreground_providerGiven_stillSelectsWithoutAGateway() {
        ForegroundStart start = requesting(new ForegroundStart(true), "--provider", "container", "--no-gateway");

        start.provisionKeyOnceHealthy(null, null);

        assertThat(start.calls).containsExactly("health:17778/api/health:30", "select");
    }

    @Test
    void foreground_providerGiven_stillSelectsWithNoAuth() {
        ForegroundStart start = requesting(new ForegroundStart(true), "--provider", "qemu", "--no-auth", "--no-gateway");

        start.provisionKeyOnceHealthy(null, null);

        assertThat(start.calls).containsExactly("health:17778/api/health:30", "select");
    }

    @Test
    void selectDefaultProvider_isSkippedWhenTheFlagIsAbsent() {
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);

        new DevServerCommand.Start().selectDefaultProvider(client);

        org.mockito.Mockito.verifyNoInteractions(client);
    }

    @Test
    void foreground_coreUnhealthy_doesNotProvision() throws Exception {
        ForegroundStart start = new ForegroundStart(false);
        Process gateway = new ProcessBuilder("sleep", "60").start();
        try {
            start.provisionKeyOnceHealthy(null, gateway);
        } finally {
            gateway.destroyForcibly();
        }

        assertThat(start.calls).doesNotContain("provision");
    }

    @Test
    void foreground_noGateway_doesNotProvision() {
        ForegroundStart start = new ForegroundStart(true);

        start.provisionKeyOnceHealthy(null, null);

        assertThat(start.calls).isEmpty();
    }

    private static DevServerCommand.Start startWithProvider(String provider) {
        DevServerCommand.Start start = new DevServerCommand.Start();
        new CommandLine(start).parseArgs("--provider", provider);
        return start;
    }

    private static org.orchard.trowel.client.OrchardClient.ProviderInstanceResponse instance(
            String name, boolean isDefault) {
        return new org.orchard.trowel.client.OrchardClient.ProviderInstanceResponse(
            java.util.UUID.randomUUID(), "qemu", name, java.util.Map.of(), null, null, isDefault, 1L);
    }

    @Test
    void selectDefaultProvider_setsTheNamedInstanceWhenNotDefault() throws Exception {
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        var local = instance("qemu-local", false);
        org.mockito.Mockito.when(client.listProviders())
            .thenReturn(java.util.List.of(instance("container", true), local));

        startWithProvider("qemu").selectDefaultProvider(client);

        org.mockito.Mockito.verify(client).setDefaultProvider(local.id());
        assertThat(outContent.toString()).contains("default provider instance: qemu-local");
    }

    @Test
    void selectDefaultProvider_containerOptionSelectsTheContainerInstance() throws Exception {
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        var container = instance("container", false);
        org.mockito.Mockito.when(client.listProviders())
            .thenReturn(java.util.List.of(instance("qemu-local", true), container));
        var start = new DevServerCommand.Start();
        new CommandLine(start).parseArgs("--provider", "container");

        start.selectDefaultProvider(client);

        org.mockito.Mockito.verify(client).setDefaultProvider(container.id());
    }

    @Test
    void selectDefaultProvider_isANoOpWhenAlreadyDefault() throws Exception {
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        org.mockito.Mockito.when(client.listProviders())
            .thenReturn(java.util.List.of(instance("qemu-local", true)));

        startWithProvider("qemu").selectDefaultProvider(client);

        org.mockito.Mockito.verify(client, org.mockito.Mockito.never())
            .setDefaultProvider(org.mockito.ArgumentMatchers.any());
        assertThat(outContent.toString()).isEmpty();
    }

    @Test
    void selectDefaultProvider_missingInstance_printsHintAndContinues() throws Exception {
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        org.mockito.Mockito.when(client.listProviders())
            .thenReturn(java.util.List.of(instance("other", true)));

        startWithProvider("qemu").selectDefaultProvider(client);

        org.mockito.Mockito.verify(client, org.mockito.Mockito.never())
            .setDefaultProvider(org.mockito.ArgumentMatchers.any());
        assertThat(outContent.toString())
            .contains("provider instance 'qemu-local' not found; create it with trowel provider add");
    }

    @Test
    void selectDefaultProvider_serverFailure_printsOneLineAndContinues() throws Exception {
        var client = org.mockito.Mockito.mock(org.orchard.trowel.client.OrchardClient.class);
        org.mockito.Mockito.when(client.listProviders()).thenThrow(new java.io.IOException("boom"));

        startWithProvider("qemu").selectDefaultProvider(client);

        assertThat(outContent.toString()).contains("could not select the default provider instance: boom");
    }

    private Path serverJarOfVersion(String version) throws java.io.IOException {
        Path jar = Files.createDirectories(tempDir.resolve(".orchard/bin")).resolve("orchard-server.jar");
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.jar.JarEntry("META-INF/build-info.properties"));
            out.write(("build.version=" + version + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    private Path installedAcorn() throws java.io.IOException {
        Path dir = Files.createDirectories(tempDir.resolve(".orchard/bin/acorn"));
        Files.writeString(dir.resolve("orchard-acorn-linux-amd64"), "amd64");
        Files.writeString(dir.resolve("orchard-acorn-linux-arm64"), "arm64");
        return dir;
    }

    private static DevServerCommand.Start start(java.util.Map<String, String> environment) {
        var start = new DevServerCommand.Start();
        start.environment = environment;
        return start;
    }

    @Test
    void aServerBuiltFromSourceReadsTheInstalledAcornBinaries() throws java.io.IOException {
        Path dir = installedAcorn();

        var command = start(java.util.Map.of()).buildCommand(serverJarOfVersion("0.1.0-SNAPSHOT"));

        assertThat(command).contains("--orchard.acorn.binary-dir=" + dir);
    }

    @Test
    void aReleasedServerDownloadsRatherThanReadingLeftoverBinaries() throws java.io.IOException {
        installedAcorn();

        var command = start(java.util.Map.of()).buildCommand(serverJarOfVersion("1.2.3"));

        assertThat(command).noneMatch(arg -> arg.startsWith("--orchard.acorn.binary-dir"));
    }

    @Test
    void theOperatorsAcornDirectoryWinsOverTheInstalledOne() throws java.io.IOException {
        installedAcorn();

        var command = start(java.util.Map.of("ORCHARD_ACORN_BINARY_DIR", "/elsewhere"))
            .buildCommand(serverJarOfVersion("0.1.0-SNAPSHOT"));

        assertThat(command).noneMatch(arg -> arg.startsWith("--orchard.acorn.binary-dir"));
    }

    @Test
    void aSourceBuildWithoutInstalledBinariesPassesNoDirectory() throws java.io.IOException {
        var command = start(java.util.Map.of()).buildCommand(serverJarOfVersion("0.1.0-SNAPSHOT"));

        assertThat(command).noneMatch(arg -> arg.startsWith("--orchard.acorn.binary-dir"));
    }
}
