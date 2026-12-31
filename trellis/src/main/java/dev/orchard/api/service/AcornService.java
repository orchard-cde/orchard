package dev.orchard.api.service;

import dev.orchard.core.model.EngineContainerPlot;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.Grove;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.nursery.container.ContainerConfig;
import dev.orchard.vine.ExecTarget;
import dev.orchard.vine.ShellQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Installs and starts the acorn daemon inside engine container groves, and revokes its secret
 * when the grove is cleared. Nothing runs when {@code orchard.acorn.enabled} is false, and VM
 * and pod groves are never touched — acorn exists only where a grove must dial the gateway out
 * of a container.
 *
 * <p>The binary (static Go builds packaged from {@code :acorn} onto the classpath), the daemon
 * config and optionally the gateway CA are copied in over {@code <cli> exec -i -u <user>} stdin
 * into {@code ~/.orchard-acorn/}, each via a temp file renamed into place, owned by the remote
 * user. The per-grove secret fence issues on every start appears only inside the config file's
 * stdin payload — never in argv, the environment, an image or a log line. The daemon is then
 * started detached, logging to {@code daemon.log} there, and checked a moment later: one that has
 * already exited fails the start. Planting does not wait for its first connection.
 */
@Service
public final class AcornService {

    private static final Logger log = LoggerFactory.getLogger(AcornService.class);
    private static final JsonMapper CONFIG_MAPPER = JsonMapper.builder().build();
    private static final long TIMEOUT_SECONDS = 120;
    private static final int SETTLE_SECONDS = 2;

    /** Used when the provider carries no gateway URL of its own. */
    public static final String DEFAULT_GATEWAY_URL = ContainerConfig.DEFAULT_GATEWAY_URL;

    private final AcornProperties properties;
    private final FenceAgentClient fence;
    private final Function<String, Optional<byte[]>> binaries;

    @Autowired
    public AcornService(AcornProperties properties, FenceAgentClient fence) {
        this(properties, fence, AcornService::classpathBinary);
    }

    AcornService(AcornProperties properties, FenceAgentClient fence,
                 Function<String, Optional<byte[]>> binaries) {
        this.properties = properties;
        this.fence = fence;
        this.binaries = binaries;
    }

    private static Optional<byte[]> classpathBinary(String goArch) {
        String resource = "/acorn/orchard-acorn-linux-" + goArch;
        try (InputStream in = AcornService.class.getResourceAsStream(resource)) {
            return in == null ? Optional.empty() : Optional.of(in.readAllBytes());
        } catch (IOException e) {
            throw new IllegalStateException("could not read packaged acorn binary " + resource, e);
        }
    }

    /**
     * Issues a fresh secret for the grove, installs the matching-arch binary and config into
     * its fruit, and starts the daemon detached. Any failure throws, and the caller blights
     * the grove — as it already does for secret delivery.
     */
    public void start(GroveProvider provider, Grove grove, Fruit fruit) {
        if (!properties.isEnabled()) {
            return;
        }
        if (!(grove.plot() instanceof EngineContainerPlot plot)) {
            return;
        }
        if (fruit.containerId() == null) {
            throw new IllegalStateException(
                "acorn cannot start in grove " + grove.id() + ": fruit " + fruit.id() + " has no container");
        }
        String containerId = fruit.containerId();
        String user = fruit.remoteUser();
        try {
            ExecTarget target = provider.execTarget(plot);
            if (target.runtime() == null) {
                throw new IllegalStateException(
                    "acorn cannot start in grove " + grove.id() + ": its plot has no container engine");
            }
            String cli = target.runtime().cli();
            String goArch = resolveGoArch(target, cli, containerId);
            byte[] binary = binaries.apply(goArch).orElseThrow(() -> new IllegalStateException(
                "no acorn binary packaged for architecture '" + goArch + "' (grove " + grove.id() + ")"));

            String secret = fence.issue(grove.id());
            String dir = resolveHome(target, containerId, user) + "/.orchard-acorn";

            install(target, containerId, user, dir, "orchard-acorn", binary, "0755");

            Map<String, Object> config = new LinkedHashMap<>();
            String gatewayUrl = provider.acornGatewayUrl(plot);
            config.put("url", gatewayUrl == null || gatewayUrl.isBlank() ? DEFAULT_GATEWAY_URL : gatewayUrl);
            config.put("groveId", grove.id().toString());
            config.put("secret", secret);
            if (properties.getCaFile() != null && !properties.getCaFile().isBlank()) {
                byte[] ca = Files.readAllBytes(Path.of(properties.getCaFile()));
                install(target, containerId, user, dir, "ca.pem", ca, "0644");
                config.put("caFile", dir + "/ca.pem");
            }
            install(target, containerId, user, dir, "config.json", CONFIG_MAPPER.writeValueAsBytes(config), "0600");

            String binaryPath = dir + "/orchard-acorn";
            String configPath = dir + "/config.json";
            String pidFile = ShellQuote.quote(dir + "/daemon.pid");
            String logFile = ShellQuote.quote(dir + "/daemon.log");
            sh(target, containerId, user, "rm -f " + pidFile);
            String startCommand = target.containerExec(containerId)
                .detach(true)
                .user(user)
                // Every SSH session in the grove inherits the daemon's umask, so only the
                // sub-shell creating the pid and log files is restricted.
                .shell("(umask 077; echo $$ > " + pidFile + "; : > " + logFile + "); exec "
                    + ShellQuote.quote(binaryPath) + " daemon --config " + ShellQuote.quote(configPath)
                    + " > " + logFile + " 2>&1")
                .commandLine();
            target.runner().execute(startCommand, TIMEOUT_SECONDS);
            requireAlive(target, containerId, user, grove.id(), pidFile, logFile);
            log.info("Started acorn in grove {} ({} binary, as {})", grove.id(), goArch, user == null ? "container default user" : user);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("starting acorn in grove " + grove.id() + " was interrupted", e);
        } catch (IOException e) {
            throw new IllegalStateException("starting acorn in grove " + grove.id() + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * Deletes the grove's secret in fence. Best-effort by design: a fence outage must never
     * block teardown (the gateway's recheck closes the live connection on its own), so failures
     * are logged here rather than thrown.
     */
    public void revoke(UUID groveId) {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            fence.revoke(groveId);
        } catch (RuntimeException e) {
            log.warn("Could not revoke the acorn secret of grove {}: {}", groveId, e.getMessage());
        }
    }

    /**
     * {@code exec -d} reports success once the process is launched, so a daemon that rejects its
     * config or CA and exits is only visible here. The command line check also rules out a zombie
     * and a reused pid.
     */
    private void requireAlive(ExecTarget target, String containerId, String user, UUID groveId,
                              String pidFile, String logFile) throws IOException, InterruptedException {
        String report = sh(target, containerId, user,
            "sleep " + SETTLE_SECONDS + "; pid=$(cat " + pidFile + " 2>/dev/null); "
                + "if [ -n \"$pid\" ] && grep -q orchard-acorn \"/proc/$pid/cmdline\" 2>/dev/null; "
                + "then echo alive; else echo dead; tail -n 5 " + logFile + " 2>/dev/null; fi").trim();
        if (!report.equals("alive")) {
            throw new IllegalStateException("acorn in grove " + groveId + " exited right after starting: "
                + report.replaceFirst("^dead\\s*", ""));
        }
    }

    /** The fruit image's architecture via {@code <cli> image inspect}, mapped to a Go arch. */
    private String resolveGoArch(ExecTarget target, String cli, String containerId) throws IOException, InterruptedException {
        String image = target.runner().execute(
            cli + " inspect --format " + ShellQuote.quote("{{.Config.Image}}") + " " + ShellQuote.quote(containerId),
            TIMEOUT_SECONDS).trim();
        String arch = target.runner().execute(
            cli + " image inspect --format " + ShellQuote.quote("{{.Architecture}}") + " " + ShellQuote.quote(image),
            TIMEOUT_SECONDS).trim();
        return switch (arch) {
            case "amd64", "x86_64" -> "amd64";
            case "arm64", "aarch64" -> "arm64";
            default -> throw new IllegalStateException(
                "unknown container architecture '" + arch + "' — no acorn binary can be selected for it");
        };
    }

    /** The remote user's home inside the fruit, from its passwd entry, falling back to {@code $HOME}. */
    private String resolveHome(ExecTarget target, String containerId, String user) throws IOException, InterruptedException {
        String effectiveUser = user != null ? user : sh(target, containerId, null, "id -un").trim();
        String home = sh(target, containerId, user,
            "getent passwd " + ShellQuote.quote(effectiveUser) + " | cut -d: -f6").trim();
        if (home.isBlank()) {
            home = sh(target, containerId, user, "printf %s \"$HOME\"").trim();
        }
        if (home.isBlank()) {
            throw new IllegalStateException("could not resolve a home directory in container " + containerId);
        }
        return home;
    }

    private String sh(ExecTarget target, String containerId, String user, String script)
            throws IOException, InterruptedException {
        String command = target.containerExec(containerId).user(user).shell(script).commandLine();
        return target.runner().execute(command, TIMEOUT_SECONDS);
    }

    /** Writes {@code content} to {@code dir/name} over stdin, via a temp file renamed into place. */
    private void install(ExecTarget target, String containerId, String user, String dir, String name,
                         byte[] content, String mode) throws IOException, InterruptedException {
        String dest = dir + "/" + name;
        String script = "set -e; umask 077; d=" + ShellQuote.quote(dir)
            + "; mkdir -p \"$d\"; t=\"$d/.install-tmp\"; trap 'rm -f \"$t\"' EXIT"
            + "; cat > \"$t\"; chmod " + mode + " \"$t\"; mv -f \"$t\" " + ShellQuote.quote(dest);
        String command = target.containerExec(containerId)
            .interactive(true, false)
            .user(user)
            .shell(script)
            .commandLine();
        target.runner().execute(command, content, TIMEOUT_SECONDS);
    }
}
