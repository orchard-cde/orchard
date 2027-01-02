package org.orchard.trowel.command;

import org.orchard.trowel.Trowel;
import org.orchard.trowel.auth.NoAuthProvider;
import org.orchard.trowel.client.OrchardClient;
import org.orchard.trowel.config.ConfigLoader;
import org.orchard.trowel.config.OrchardConfig;
import org.orchard.trowel.ssh.SshKeyPaths;
import org.orchard.trowel.ssh.SshKeyStore;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

@Command(
    name = "dev-server",
    description = "Manage the local Orchard development server",
    subcommands = {
        DevServerCommand.Start.class,
        DevServerCommand.Stop.class,
        DevServerCommand.Status.class
    }
)
public class DevServerCommand implements Callable<Integer> {

    // Dev-only shared secret between fence's gateway OAuth2 client and the gateway's
    // client_credentials login. Fence and gateway MUST be launched with the same value
    // or the gateway's token exchange against fence will fail with invalid_client.
    static final String DEV_GATEWAY_CLIENT_SECRET = "orchard-dev-gateway-secret";

    // Only selects fence's client_secret_basic registration for orchard-ui; it protects nothing.
    static final String DEV_UI_CLIENT_SECRET = "orchard-dev-ui-secret";

    // The gateway's admin/actuator port (server.port), separate from its SSH port.
    static final int GATEWAY_ADMIN_PORT = 18081;

    static final String DEV_SERVER_KEY = "dev-server";

    @ParentCommand
    Trowel parent;

    static Path orchardHome() {
        return Path.of(System.getProperty("user.home"), ".orchard");
    }

    static Path pidFile() {
        return orchardHome().resolve("run").resolve("orchard-server.pid");
    }

    static Path logFile() {
        return orchardHome().resolve("logs").resolve("orchard-server.log");
    }

    static Path serverBinary() {
        return orchardHome().resolve("bin").resolve("orchard-server.jar");
    }

    static Path uiPidFile() {
        return orchardHome().resolve("run").resolve("orchard-ui.pid");
    }

    static Path uiLogFile() {
        return orchardHome().resolve("logs").resolve("orchard-ui.log");
    }

    static Path uiBackendBinary() {
        return orchardHome().resolve("bin").resolve("orchard-ui-backend");
    }

    static Path fenceBinary() {
        return orchardHome().resolve("bin").resolve("fence.jar");
    }

    static Path fencePidFile() {
        return orchardHome().resolve("run").resolve("orchard-fence.pid");
    }

    static Path fenceLogFile() {
        return orchardHome().resolve("logs").resolve("orchard-fence.log");
    }

    static Path gatewayBinary() {
        return orchardHome().resolve("bin").resolve("gateway.jar");
    }

    static Path gatewayPidFile() {
        return orchardHome().resolve("run").resolve("orchard-gateway.pid");
    }

    static Path gatewayLogFile() {
        return orchardHome().resolve("logs").resolve("orchard-gateway.log");
    }

    /** Where the gateway writes its generated CA, which trellis delivers into container groves. */
    static Path acornCaPath() {
        return orchardHome().resolve("gateway-ca.pem");
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // Same key path trellis/QEMU resolves by default (QemuPlatformDefaults.defaultSshKeyPath()):
    // ~/.ssh/orchard_ed25519. The gateway's internal-ssh-key-path must match this for the seeded
    // default instance. Other instances supply their own sshKeyPath, yet the gateway relays with
    // this one key (a known limitation).
    static String internalSshKeyPath() {
        return Path.of(System.getProperty("user.home"), ".ssh", "orchard_ed25519").toString();
    }

    @Override
    public Integer call() {
        picocli.CommandLine.usage(this, System.out);
        return 0;
    }

    @Command(name = "start", description = "Start the local Orchard development server")
    public static class Start implements Callable<Integer> {

        @ParentCommand
        DevServerCommand parent;

        @Option(names = {"--foreground", "-f"}, description = "Run in foreground (default: background)")
        boolean foreground;

        @Option(names = {"--verbose", "-v"}, description = "Enable debug logging")
        boolean verbose;

        @Option(names = {"--port", "-p"}, description = "UI (browser) port (default: 17777)", defaultValue = "17777")
        int port = 17777;

        @Option(names = {"--core-port"}, description = "Orchard core API port (default: 17778)", defaultValue = "17778")
        int corePort = 17778;

        @Option(names = {"--no-ui"}, description = "Start orchard core only, without the UI")
        boolean noUi;

        @Option(names = {"--ui-version"}, description = "orchard-ui-backend release version to run")
        String uiVersion;

        @Option(names = {"--open"}, description = "Open the UI in your browser once it is ready")
        boolean open;

        @Option(names = {"--fence-port"}, description = "Fence auth server port (default: 17779)", defaultValue = "17779")
        int fencePort = 17779;

        @Option(names = {"--no-auth"}, description = "Start without the fence auth server (disables OAuth2)")
        boolean noAuth;

        @Option(names = {"--gateway-ssh-port"}, description = "SSH gateway port (default: 12222)", defaultValue = "12222")
        int gatewaySshPort = 12222;

        @Option(names = {"--provider"}, description = "Provider instance to make the default: qemu (qemu-local) or container (container); applied only when given")
        String provider;

        @Option(names = {"--no-gateway"}, description = "Start without the SSH gateway")
        boolean noGateway;

        // Test seam: the environment the server inherits.
        Map<String, String> environment = System.getenv();

        // Shared by fence and trellis for one start. Passed in their environments, never in argv.
        final String trellisClientSecret = newSecret();

        // Test seam: override the core port without picocli parsing.
        void setCorePortForTest(int p) { this.corePort = p; }

        // Test seam: override the fence port without picocli parsing.
        void setFencePortForTest(int p) { this.fencePort = p; }

        // Test seam: override the gateway SSH port without picocli parsing.
        void setGatewaySshPortForTest(int p) { this.gatewaySshPort = p; }

        // The gateway requires client_credentials auth against fence, so it cannot run
        // without fence up. --no-auth implies --no-gateway.
        boolean shouldStartGateway() {
            return !noAuth && !noGateway;
        }

        @Override
        public Integer call() {
            try {
                if (isServerRunning()) {
                    System.out.println("Orchard dev-server is already running.");
                    printConnectionInfo(port);
                    return 0;
                }

                Path coreBinary = serverBinary();
                if (!Files.isRegularFile(coreBinary) || !Files.isReadable(coreBinary)) {
                    System.err.println("Orchard server JAR not found at: " + coreBinary);
                    System.err.println();
                    System.err.println("Build it from source with:");
                    System.err.println("  ./gradlew :trellis:bootJar");
                    System.err.println();
                    System.err.println("Then install it:");
                    System.err.println("  mkdir -p " + coreBinary.getParent());
                    System.err.println("  cp trellis/build/libs/trellis-<version>.jar " + coreBinary);
                    System.err.println();
                    System.err.println("Or build and install it in one step with:");
                    System.err.println("  ./gradlew install");
                    return 1;
                }

                ensureDirectories();

                if (!noAuth) {
                    Path fenceJar = fenceBinary();
                    if (!Files.isRegularFile(fenceJar) || !Files.isReadable(fenceJar)) {
                        System.err.println("Fence auth server JAR not found at: " + fenceJar);
                        System.err.println();
                        System.err.println("Build it from source with:");
                        System.err.println("  ./gradlew :fence:bootJar");
                        System.err.println();
                        System.err.println("Then install it:");
                        System.err.println("  mkdir -p " + fenceJar.getParent());
                        System.err.println("  cp fence/build/libs/fence-*.jar " + fenceJar);
                        return 1;
                    }
                } else {
                    System.out.println("Skipping gateway: it requires the fence auth server (use without --no-auth to enable it).");
                }

                if (shouldStartGateway()) {
                    Path gatewayJar = gatewayBinary();
                    if (!Files.isRegularFile(gatewayJar) || !Files.isReadable(gatewayJar)) {
                        System.err.println("Gateway JAR not found at: " + gatewayJar);
                        System.err.println();
                        System.err.println("Build it from source with:");
                        System.err.println("  ./gradlew :gateway:bootJar");
                        System.err.println();
                        System.err.println("Then install it:");
                        System.err.println("  mkdir -p " + gatewayJar.getParent());
                        System.err.println("  cp gateway/build/libs/gateway-*.jar " + gatewayJar);
                        return 1;
                    }
                } else if (!noAuth) {
                    System.out.println("Skipping gateway: disabled via --no-gateway.");
                }

                // Resolve the UI binary before launching anything so a failure starts nothing
                Path uiBinary = null;
                if (!noUi && !foreground) {
                    try {
                        String v = uiVersion != null && !uiVersion.isBlank() ? uiVersion
                                 : org.orchard.trowel.devserver.UiBackendResolver.DEFAULT_UI_VERSION;
                        uiBinary = new org.orchard.trowel.devserver.UiBackendResolver(uiBackendBinary(), v).resolve();
                    } catch (org.orchard.trowel.devserver.UiBackendUnavailableException e) {
                        System.err.println(e.getMessage());
                        return 1;
                    }
                }

                // Foreground can't run the UI: it blocks on core's inheritIO
                if (foreground && !noUi) {
                    System.out.println("foreground mode runs core only (:" + corePort + "); omit -f to also run the UI");
                }

                Process fenceProcess = null;
                if (!noAuth) {
                    fenceProcess = startFence();
                    if (fenceProcess == null) {
                        return 1;
                    }
                }
                var command = buildCommand(coreBinary);

                if (foreground) {
                    return runForeground(command, fenceProcess);
                } else {
                    return runBackground(command, uiBinary, fenceProcess);
                }

            } catch (Exception e) {
                System.err.println("Failed to start dev-server: " + e.getMessage());
                return 1;
            }
        }

        ArrayList<String> buildCommand(Path jar) {
            var command = new ArrayList<String>();
            command.add("java");
            command.add("-jar");
            command.add(jar.toString());
            command.add("--spring.profiles.active=devserver");
            command.add("--server.port=" + corePort);
            command.add("--orchard.gateway.ssh-port=" + gatewaySshPort);

            if (verbose) {
                command.add("--logging.level.org.orchard=DEBUG");
            }

            if (noAuth) {
                command.add("--orchard.security.oauth2.enabled=false");
            } else {
                command.add("--spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:" + fencePort);
            }

            // Without a gateway nothing would accept acorn's connection, so it stays disabled.
            if (shouldStartGateway()) {
                command.add("--orchard.acorn.enabled=true");
                command.add("--orchard.acorn.ca-file=" + acornCaPath());
                command.add("--orchard.acorn.fence.base-url=http://localhost:" + fencePort);
                // A source build has no release to download acorn from. An argument would
                // override the operator's variable, so it is only added when that is unset.
                Path acorn = orchardHome().resolve("bin").resolve("acorn");
                if (!environment.containsKey("ORCHARD_ACORN_BINARY_DIR") && Files.isDirectory(acorn)
                        && isSourceBuild(jar)) {
                    command.add("--orchard.acorn.binary-dir=" + acorn);
                }
            }

            return command;
        }

        private static boolean isSourceBuild(Path serverJar) {
            try (var jar = new java.util.jar.JarFile(serverJar.toFile())) {
                var entry = jar.getEntry("META-INF/build-info.properties");
                if (entry == null) {
                    return false;
                }
                var info = new java.util.Properties();
                try (var in = jar.getInputStream(entry)) {
                    info.load(in);
                }
                return info.getProperty("build.version", "").endsWith("-SNAPSHOT");
            } catch (IOException e) {
                return false;
            }
        }

        /**
         * Foreground counterpart of the background path's post-start steps: selects the requested
         * default provider once core is healthy, and provisions the connect key when the gateway is up.
         */
        void provisionKeyOnceHealthy(Process core, Process gateway) {
            if (gateway == null && provider == null) {
                return;
            }
            System.out.print("  Waiting for server to start");
            if (!waitForHealth(core, corePort, "/api/health", 30)) {
                System.out.println(" not ready; default provider and connect key not configured.");
                return;
            }
            System.out.println(" ready!");
            selectDefaultProvider(coreClient());
            if (gateway != null) {
                provisionKey(coreClient());
            }
        }

        private OrchardClient coreClient() {
            return new OrchardClient(coreUrl(),
                parent != null && parent.parent != null ? parent.parent.getAuthProvider() : new NoAuthProvider());
        }

        private String coreUrl() {
            return "http://localhost:" + corePort;
        }

        void selectDefaultProvider(OrchardClient client) {
            if (provider == null) {
                return;
            }
            String name = "container".equals(provider) ? "container" : "qemu-local";
            try {
                var instance = client.listProviders().stream()
                    .filter(p -> name.equals(p.name()))
                    .findFirst();
                if (instance.isEmpty()) {
                    System.out.println("  provider instance '" + name
                        + "' not found; create it with trowel provider add");
                    return;
                }
                if (instance.get().isDefault()) {
                    return;
                }
                client.setDefaultProvider(instance.get().id());
                System.out.println("  default provider instance: " + name);
            } catch (Exception e) {
                String message = e.getMessage();
                if (message != null
                    && (message.startsWith("Server returned 401") || message.startsWith("Server returned 403"))) {
                    System.out.println("  --provider needs a login: run trowel login, then trowel provider default " + name);
                    return;
                }
                System.out.println("  could not select the default provider instance: " + message);
            }
        }

        void provisionKey(OrchardClient client) {
            try {
                String targetName = parent != null && parent.parent != null ? parent.parent.getTargetName() : null;
                OrchardConfig config = ConfigLoader.load();
                if (config != null && config.targets() != null) {
                    String name = targetName != null ? targetName : config.active();
                    OrchardConfig.Target target = name == null ? null : config.targets().get(name);
                    if (target != null && !isCoreUrl(target.server())) {
                        return;
                    }
                    if (target != null && target.sshKey() != null
                            && Files.exists(SshKeyPaths.privateKey(target.sshKey()))) {
                        return;
                    }
                }

                OrchardConfig planned = SshKeyCommand.planSshKey(DEV_SERVER_KEY, targetName, coreUrl());
                SshKeyStore.loadOrCreate(DEV_SERVER_KEY);
                String publicLine = Files.readString(SshKeyPaths.publicKey(DEV_SERVER_KEY)).trim();
                boolean registered = client.listSshPublicKeys().stream()
                    .anyMatch(k -> publicLine.equals(k.publicKey() == null ? null : k.publicKey().trim()));
                if (!registered) {
                    client.registerSshPublicKey(DEV_SERVER_KEY, publicLine);
                }
                ConfigLoader.save(planned);
            } catch (SshKeyCommand.TargetNotFoundException e) {
                System.err.println(e.getMessage());
            } catch (Exception e) {
                String message = String.valueOf(e.getMessage());
                if (message.startsWith("Server returned 401") || message.startsWith("Server returned 403")) {
                    System.out.println("  connect needs a registered key: run trowel login, then trowel ssh-key add");
                } else {
                    System.err.println("  could not provision the connect key: " + message);
                }
            }
        }

        /** A target on another server must never get this dev-server's key or send its credentials here. */
        private boolean isCoreUrl(String server) {
            return server != null && server.replaceAll("/+$", "").equals(coreUrl());
        }

        ArrayList<String> buildUiCommand(Path uiBinary) {
            var command = new ArrayList<String>();
            command.add(uiBinary.toString());
            command.add("--server.port=" + port);
            return command;
        }

        Map<String, String> coreEnv() {
            return shouldStartGateway()
                    ? Map.of("ORCHARD_ACORN_FENCE_CLIENT_SECRET", trellisClientSecret)
                    : Map.of();
        }

        Map<String, String> fenceEnv() {
            if (!shouldStartGateway()) {
                return Map.of("FENCE_CLIENT_SECRET", DEV_UI_CLIENT_SECRET);
            }
            return Map.of(
                    "FENCE_CLIENT_SECRET", DEV_UI_CLIENT_SECRET,
                    "FENCE_TRELLIS_CLIENT_SECRET", trellisClientSecret);
        }

        Map<String, String> uiEnv() {
            if (noAuth) {
                return Map.of("ORCHARD_CORE_BASE_URL", "http://localhost:" + corePort);
            }
            return Map.of(
                    "ORCHARD_CORE_BASE_URL", "http://localhost:" + corePort,
                    "ORCHARD_FENCE_ISSUER_URI", "http://localhost:" + fencePort,
                    "ORCHARD_FENCE_CLIENT_SECRET", DEV_UI_CLIENT_SECRET);
        }

        private int runForeground(ArrayList<String> command, Process fenceProcess) throws IOException, InterruptedException {
            System.out.println("\u001B[1;32mStarting Orchard dev-server (foreground)...\u001B[0m");
            System.out.println("  Port: " + corePort);
            if (fenceProcess != null) {
                System.out.println("  Fence: http://localhost:" + fencePort);
            }
            System.out.println("  Press Ctrl+C to stop");
            System.out.println();

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.environment().putAll(coreEnv());
            pb.inheritIO();
            Process process = pb.start();

            // Best-effort start the gateway before core is healthy (it lazily contacts fence/trellis
            // on first SSH session); only key provisioning waits for core.
            Process gatewayProcess = null;
            if (shouldStartGateway()) {
                gatewayProcess = startGateway();
            }

            Process fenceFinal = fenceProcess;
            Process gatewayFinal = gatewayProcess;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (process.isAlive()) {
                    process.destroy();
                }
                if (fenceFinal != null && fenceFinal.isAlive()) {
                    fenceFinal.destroy();
                }
                if (gatewayFinal != null && gatewayFinal.isAlive()) {
                    gatewayFinal.destroy();
                }
            }));

            provisionKeyOnceHealthy(process, gatewayProcess);

            int exitCode = process.waitFor();

            if (fenceFinal != null && fenceFinal.isAlive()) {
                fenceFinal.destroy();
                fenceFinal.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
                Files.deleteIfExists(fencePidFile());
            }
            if (gatewayFinal != null && gatewayFinal.isAlive()) {
                gatewayFinal.destroy();
                gatewayFinal.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
                Files.deleteIfExists(gatewayPidFile());
            }
            return exitCode;
        }

        private int runBackground(ArrayList<String> command, Path uiBinary, Process fenceProcess) throws IOException, InterruptedException {
            System.out.println("\u001B[1;32mStarting Orchard dev-server...\u001B[0m");

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.environment().putAll(coreEnv());
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile().toFile()));
            pb.redirectErrorStream(true);
            Process process = pb.start();

            long pid = process.pid();
            Files.writeString(pidFile(), pid + "\n" + corePort);

            System.out.println("  Core PID: " + pid);
            System.out.println("  Core logs: " + logFile());

            System.out.print("  Waiting for server to start");
            boolean coreHealthy = waitForHealth(process, corePort, "/api/health", 30);

            if (!coreHealthy) {
                process.destroy();
                Files.deleteIfExists(pidFile());
                if (fenceProcess != null && fenceProcess.isAlive()) {
                    fenceProcess.destroy();
                    Files.deleteIfExists(fencePidFile());
                }
                if (!process.isAlive()) {
                    System.out.println(" exited.");
                    System.err.println("orchard core exited on startup - check " + logFile());
                } else {
                    System.out.println(" timed out.");
                    System.err.println("orchard core did not become healthy in time - check " + logFile());
                }
                return 1;
            }

            System.out.println(" ready!");
            selectDefaultProvider(coreClient());

            // Gateway needs trellis (core) + fence up, so it only starts once core is healthy.
            Process gatewayProcess = null;
            if (shouldStartGateway()) {
                gatewayProcess = startGateway();
                if (gatewayProcess == null) {
                    process.destroy();
                    Files.deleteIfExists(pidFile());
                    if (fenceProcess != null && fenceProcess.isAlive()) {
                        fenceProcess.destroy();
                        Files.deleteIfExists(fencePidFile());
                    }
                    return 1;
                }
                provisionKey(coreClient());
            }

            if (uiBinary != null) {
                int r = startUiBackend(uiBinary, process);
                if (r != 0) {
                    if (fenceProcess != null && fenceProcess.isAlive()) {
                        fenceProcess.destroy();
                        Files.deleteIfExists(fencePidFile());
                    }
                    if (gatewayProcess != null && gatewayProcess.isAlive()) {
                        gatewayProcess.destroy();
                        Files.deleteIfExists(gatewayPidFile());
                    }
                    return r;
                }
                printConnectionInfo(port);
            } else {
                printCoreOnlyInfo(corePort);
            }
            return 0;
        }

        boolean waitForHealth(Process process, int port, String healthPath, int timeoutSeconds) {
            HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();

            long deadline = System.currentTimeMillis() + (timeoutSeconds * 1000L);

            while (System.currentTimeMillis() < deadline) {
                // Bail fast if the process already died
                if (process != null && !process.isAlive()) {
                    System.out.println(" exited.");
                    return false;
                }
                try {
                    Thread.sleep(1000);
                    System.out.print(".");

                    HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + healthPath))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build();

                    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() < 400) {
                        return true;
                    }
                } catch (Exception e) {
                }
            }
            return false;
        }

        private int startUiBackend(Path uiBinary, Process coreProcess) throws IOException, InterruptedException {
            System.out.println("\u001B[1;32mStarting orchard-ui...\u001B[0m");
            ProcessBuilder pb = new ProcessBuilder(buildUiCommand(uiBinary));
            pb.environment().putAll(uiEnv());
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(uiLogFile().toFile()));
            pb.redirectErrorStream(true);
            Process ui = pb.start();
            Files.writeString(uiPidFile(), ui.pid() + "\n" + port);

            System.out.print("  Waiting for UI to start");
            boolean uiHealthy = waitForHealth(ui, port, "/actuator/health", 30);
            if (!uiHealthy) {
                ui.destroy();
                Files.deleteIfExists(uiPidFile());
                coreProcess.destroy();
                Files.deleteIfExists(pidFile());
                if (!ui.isAlive()) {
                    System.out.println(" exited.");
                    System.err.println("orchard-ui exited on startup - check " + uiLogFile());
                } else {
                    System.out.println(" timed out.");
                    System.err.println("orchard-ui did not become healthy in time - check " + uiLogFile());
                }
                return 1;
            }
            System.out.println(" ready!");

            if (open) {
                String url = "http://localhost:" + port;
                String os = System.getProperty("os.name").toLowerCase();
                String opener = os.contains("mac") || os.contains("darwin") ? "open" : "xdg-open";
                try { new ProcessBuilder(opener, url).start(); }
                catch (IOException ex) { System.out.println("  (could not auto-open browser: " + ex.getMessage() + ")"); }
            }
            return 0;
        }

        // Fence's gateway-client secret MUST match the gateway's oauth2.client-secret
        // (see buildGatewayCommand) or the gateway's client_credentials login to fence fails.
        ArrayList<String> buildFenceCommand(Path fenceJar) {
            var command = new ArrayList<String>();
            command.add("java");
            command.add("-jar");
            command.add(fenceJar.toString());
            command.add("--server.port=" + fencePort);
            command.add("--fence.issuer=http://localhost:" + fencePort);
            command.add("--spring.profiles.active=standalone");
            command.add("--fence.gateway-client.client-secret=" + DEV_GATEWAY_CLIENT_SECRET);
            command.add("--fence.client.redirect-uri=http://localhost:" + port + "/login/oauth2/code/fence");
            command.add("--fence.client.post-logout-redirect-uri=http://localhost:" + port + "/");
            return command;
        }

        private Process startFence() throws IOException {
            var fenceJar = fenceBinary();
            System.out.println("  Fence: starting on port " + fencePort);

            ProcessBuilder pb = new ProcessBuilder(buildFenceCommand(fenceJar));
            pb.environment().putAll(fenceEnv());
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(fenceLogFile().toFile()));
            pb.redirectErrorStream(true);
            Process process = pb.start();

            Files.writeString(fencePidFile(), process.pid() + "\n" + fencePort);

            System.out.println("    PID: " + process.pid());
            System.out.println("    Logs: " + fenceLogFile());

            System.out.print("  Waiting for fence to start");
            boolean healthy = waitForHealth(process, fencePort, "/actuator/health", 15);
            if (!healthy) {
                process.destroy();
                Files.deleteIfExists(fencePidFile());
                if (!process.isAlive()) {
                    System.out.println(" exited.");
                    System.err.println("fence exited on startup - check " + fenceLogFile());
                } else {
                    System.out.println(" timed out.");
                    System.err.println("fence did not become healthy in time - check " + fenceLogFile());
                }
                return null;
            }
            System.out.println(" ready!");
            return process;
        }

        // Gateway's ssh-port is what cultivators connect to; its own admin/actuator
        // endpoint (health checks) lives on GATEWAY_ADMIN_PORT (server.port), separate
        // from the ssh-port. internal-ssh-key-path MUST match the key trellis/QEMU
        // authorizes on seedlings (see DevServerCommand.internalSshKeyPath()), and
        // oauth2.client-secret MUST match fence's gateway-client secret (buildFenceCommand).
        ArrayList<String> buildGatewayCommand(Path gatewayJar) {
            var command = new ArrayList<String>();
            command.add("java");
            command.add("-jar");
            command.add(gatewayJar.toString());
            command.add("--server.port=" + GATEWAY_ADMIN_PORT);
            command.add("--orchard.gateway.ssh-port=" + gatewaySshPort);
            command.add("--orchard.gateway.internal-ssh-key-path=" + internalSshKeyPath());
            command.add("--orchard.gateway.fence.issuer-uri=http://localhost:" + fencePort);
            command.add("--orchard.gateway.trellis.base-url=http://localhost:" + corePort);
            command.add("--orchard.gateway.oauth2.client-secret=" + DEV_GATEWAY_CLIENT_SECRET);
            command.add("--orchard.gateway.acorn-ca-path=" + acornCaPath());
            return command;
        }

        private Process startGateway() throws IOException {
            var gatewayJar = gatewayBinary();
            System.out.println("  Gateway: starting on SSH port " + gatewaySshPort);

            ProcessBuilder pb = new ProcessBuilder(buildGatewayCommand(gatewayJar));
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(gatewayLogFile().toFile()));
            pb.redirectErrorStream(true);
            Process process = pb.start();

            Files.writeString(gatewayPidFile(), process.pid() + "\n" + gatewaySshPort);

            System.out.println("    PID: " + process.pid());
            System.out.println("    Logs: " + gatewayLogFile());

            System.out.print("  Waiting for gateway to start");
            boolean healthy = waitForHealth(process, GATEWAY_ADMIN_PORT, "/actuator/health", 15);
            if (!healthy) {
                process.destroy();
                Files.deleteIfExists(gatewayPidFile());
                if (!process.isAlive()) {
                    System.out.println(" exited.");
                    System.err.println("gateway exited on startup - check " + gatewayLogFile());
                } else {
                    System.out.println(" timed out.");
                    System.err.println("gateway did not become healthy in time - check " + gatewayLogFile());
                }
                return null;
            }
            System.out.println(" ready!");
            return process;
        }
    }

    @Command(name = "stop", description = "Stop the local Orchard development server")
    public static class Stop implements Callable<Integer> {

        @ParentCommand
        DevServerCommand parent;

        private void stopOne(Path pidFile, String label) throws IOException {
            if (!Files.exists(pidFile)) {
                return;
            }
            try {
                long processId = Long.parseLong(Files.readAllLines(pidFile).getFirst().trim());
                ProcessHandle.of(processId).ifPresentOrElse(handle -> {
                    System.out.println("Stopping " + label + " (PID: " + processId + ")...");
                    handle.destroy();
                    boolean exited = handle.onExit()
                        .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                        .handle((result, ex) -> ex == null)
                        .join();
                    if (!exited) {
                        System.err.println(label + " did not stop gracefully, force killing...");
                        handle.destroyForcibly();
                    }
                }, () -> System.out.println(label + " process " + processId + " not running (stale PID file)."));
            } catch (NumberFormatException ignored) {
                // unreadable pid file; fall through to deletion
            }
            Files.deleteIfExists(pidFile);
        }

        @Override
        public Integer call() {
            try {
                if (!Files.exists(pidFile()) && !Files.exists(uiPidFile())
                        && !Files.exists(fencePidFile()) && !Files.exists(gatewayPidFile())) {
                    System.out.println("Orchard dev-server is not running (no PID file found).");
                    return 0;
                }
                stopOne(gatewayPidFile(), "orchard gateway"); // consumer of core+fence, stop first
                stopOne(uiPidFile(), "orchard-ui");       // proxy first
                stopOne(pidFile(), "orchard core");       // then upstream
                stopOne(fencePidFile(), "orchard fence"); // fence last (core depends on it)
                System.out.println("\u001B[1;32mOrchard dev-server stopped.\u001B[0m");
                return 0;
            } catch (Exception e) {
                System.err.println("Failed to stop dev-server: " + e.getMessage());
                return 1;
            }
        }
    }

    @Command(name = "status", description = "Check the status of the local Orchard development server")
    public static class Status implements Callable<Integer> {

        @ParentCommand
        DevServerCommand parent;

        @Override
        public Integer call() {
            try {
                ServerInfo info = readServerInfo();
                if (info == null) {
                    System.out.println("Orchard dev-server: \u001B[31mstopped\u001B[0m");
                    return 0;
                }

                boolean processAlive = ProcessHandle.of(info.pid())
                    .map(ProcessHandle::isAlive)
                    .orElse(false);

                if (!processAlive) {
                    System.out.println("Orchard dev-server: \u001B[31mstopped\u001B[0m (stale PID file)");
                    Files.deleteIfExists(pidFile());
                    return 0;
                }

                System.out.println("Orchard dev-server: \u001B[1;32mrunning\u001B[0m");
                System.out.println("  PID: " + info.pid());

                try {
                    HttpClient client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(2))
                        .build();

                    HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + info.port() + "/api/health"))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build();

                    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() < 400) {
                        System.out.println("  URL: http://localhost:" + info.port());
                        System.out.println("  Health: UP");
                    }
                } catch (Exception e) {
                    System.out.println("  Health: starting or unreachable");
                }

                System.out.println("  Logs: " + logFile());

                ServerInfo ui = readUiInfo();
                if (ui != null && ProcessHandle.of(ui.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                    System.out.println("  UI PID: " + ui.pid());
                    System.out.println("  UI URL: http://localhost:" + ui.port());
                } else if (ui != null) {
                    Files.deleteIfExists(uiPidFile());
                }

                ServerInfo fence = readFenceInfo();
                if (fence != null && ProcessHandle.of(fence.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                    System.out.println("  Fence PID: " + fence.pid());
                    System.out.println("  Fence URL: http://localhost:" + fence.port());
                } else if (fence != null) {
                    Files.deleteIfExists(fencePidFile());
                }

                ServerInfo gateway = readGatewayInfo();
                if (gateway != null && ProcessHandle.of(gateway.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                    System.out.println("  Gateway PID: " + gateway.pid());
                    System.out.println("  Gateway SSH port: " + gateway.port());
                } else if (gateway != null) {
                    Files.deleteIfExists(gatewayPidFile());
                }
                return 0;

            } catch (Exception e) {
                System.err.println("Failed to check status: " + e.getMessage());
                return 1;
            }
        }
    }

    record ServerInfo(long pid, int port) {}

    static ServerInfo readInfo(Path pidFile, int defaultPort) {
        if (!Files.exists(pidFile)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(pidFile);
            long pid = Long.parseLong(lines.getFirst().trim());
            int port = lines.size() > 1 ? Integer.parseInt(lines.get(1).trim()) : defaultPort;
            return new ServerInfo(pid, port);
        } catch (Exception e) { return null; }
    }

    static ServerInfo readServerInfo() { return readInfo(pidFile(), 17778); }

    static ServerInfo readUiInfo()     { return readInfo(uiPidFile(), 17777); }

    static ServerInfo readFenceInfo()  { return readInfo(fencePidFile(), 17779); }

    static ServerInfo readGatewayInfo() { return readInfo(gatewayPidFile(), 12222); }

    private static boolean isServerRunning() {
        ServerInfo info = readServerInfo();
        if (info == null) {
            return false;
        }
        return ProcessHandle.of(info.pid())
            .map(ProcessHandle::isAlive)
            .orElse(false);
    }

    private static void ensureDirectories() throws IOException {
        Files.createDirectories(orchardHome().resolve("bin"));
        Files.createDirectories(orchardHome().resolve("run"));
        Files.createDirectories(orchardHome().resolve("logs"));
        Files.createDirectories(orchardHome().resolve("data"));
    }

    private static void printConnectionInfo(int port) {
        System.out.println();
        System.out.println("  \u001B[1mOrchard dev-server\u001B[0m");
        System.out.println("  UI:   http://localhost:" + port);
        System.out.println("  (API is proxied through the UI at /api)");
        System.out.println();
        System.out.println("  Use 'trowel grove list' to get started.");
        System.out.println("  Use 'trowel dev-server stop' to shut down.");
    }

    private static void printCoreOnlyInfo(int corePort) {
        System.out.println();
        System.out.println("  \u001B[1mOrchard dev-server (core only)\u001B[0m");
        System.out.println("  API:  http://localhost:" + corePort + "/api");
        System.out.println();
        System.out.println("  Use 'trowel dev-server stop' to shut down.");
    }
}
