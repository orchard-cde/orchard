package dev.orchard.apiary.adapter;

import dev.orchard.apiary.BeeKeeper;
import dev.orchard.apiary.BeeProvisioningException;
import dev.orchard.core.model.Bee;
import dev.orchard.core.model.BeeHealth;
import dev.orchard.core.model.BeeSpec;
import dev.orchard.core.model.BeeType;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ShellQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * BeeKeeper for Claude Code. Installs the native build on the plot if missing; the cultivator
 * launches {@code claude} themselves, so release() and smoke() start and stop nothing.
 */
public class ClaudeCodeBeeKeeper implements BeeKeeper {

    private static final Logger log = LoggerFactory.getLogger(ClaudeCodeBeeKeeper.class);

    private static final String INSTALL_SCRIPT_URL = "https://claude.ai/install.sh";
    private static final String INSTALL_SCRIPT_PATH = "/tmp/claude-code-install.sh";
    private static final long INSTALL_TIMEOUT_SECONDS = 300;
    private static final long VERSION_PROBE_TIMEOUT_SECONDS = 5;
    private static final String INSTALL_DIR_BIN = "$HOME/.local/bin/claude";
    private static final String RESOLVE_BINARY =
        "command -v claude || { test -x \"" + INSTALL_DIR_BIN + "\" && echo \"" + INSTALL_DIR_BIN + "\"; }";
    private static final Pattern VERSION_PATTERN =
        Pattern.compile("^(stable|latest|[0-9]+\\.[0-9]+\\.[0-9]+(-\\S+)?)$");
    private static final String CONFIG_KEY_MODE = "mode";
    private static final String MODE_INTERACTIVE = "interactive";

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @Override
    public BeeType getBeeType() {
        return BeeType.CLAUDE_CODE;
    }

    @Override
    public CompletableFuture<Bee> install(Bee bee, BeeSpec spec, CommandRunner runner,
            String workspaceRoot) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                requireInteractiveMode(bee, spec);
                String version = requireValidVersion(bee, spec);
                ensureBinaryInstalled(bee, runner, version);
                return bee;
            } catch (IOException e) {
                throw new BeeProvisioningException("Failed to install Claude Code for bee " + bee.id(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BeeProvisioningException("Interrupted while installing Claude Code for bee " + bee.id(), e);
            }
        }, executor);
    }

    @Override
    public CompletableFuture<Bee> release(Bee bee, CommandRunner runner, String workspaceRoot) {
        return CompletableFuture.completedFuture(bee);
    }

    @Override
    public CompletableFuture<Bee> smoke(Bee bee, CommandRunner runner) {
        return CompletableFuture.completedFuture(bee);
    }

    @Override
    public CompletableFuture<BeeHealth> inspect(Bee bee, CommandRunner runner) {
        return CompletableFuture.supplyAsync(() -> {
            String binary = resolveBinary(runner);
            boolean alive = binary != null;
            boolean responsive = alive && isResponsive(runner, binary);
            return new BeeHealth(alive, responsive, null, Instant.now());
        }, executor);
    }

    @Override
    public Map<String, String> prerequisites() {
        return Map.of(
            "curl", "required to fetch the Claude Code install script",
            "bash", "required to run the Claude Code install script"
        );
    }

    @Override
    public boolean launchedByCultivator() {
        return true;
    }

    private void requireInteractiveMode(Bee bee, BeeSpec spec) {
        String mode = spec.configOverrides().get(CONFIG_KEY_MODE);
        if (mode != null && !MODE_INTERACTIVE.equalsIgnoreCase(mode.strip())) {
            throw new BeeProvisioningException("Claude Code bee " + bee.id() + " supports only mode '"
                + MODE_INTERACTIVE + "', got '" + mode + "'");
        }
    }

    private String requireValidVersion(Bee bee, BeeSpec spec) {
        if (spec.version() == null || spec.version().isBlank()) {
            return null;
        }
        String version = spec.version().strip();
        if (!VERSION_PATTERN.matcher(version).matches()) {
            throw new BeeProvisioningException("Invalid Claude Code version for bee " + bee.id()
                + "; expected stable, latest or a semantic version such as 2.1.89");
        }
        return version;
    }

    private void ensureBinaryInstalled(Bee bee, CommandRunner runner, String version)
            throws IOException, InterruptedException {
        if (tryResolve(runner) != null) {
            log.info("Claude Code already installed for bee {}; skipping install{}", bee.id(),
                version == null ? "" : ", requested version not enforced");
            return;
        }
        String command = "curl -fsSL " + INSTALL_SCRIPT_URL + " -o " + INSTALL_SCRIPT_PATH
            + " && bash " + INSTALL_SCRIPT_PATH + (version == null ? "" : " " + ShellQuote.quote(version));
        runner.execute(command, INSTALL_TIMEOUT_SECONDS);
        if (tryResolve(runner) == null) {
            throw new BeeProvisioningException("Claude Code install finished for bee " + bee.id()
                + " but no claude binary was found on PATH or at ~/.local/bin/claude");
        }
    }

    private String tryResolve(CommandRunner runner) throws InterruptedException {
        try {
            String path = runner.execute(RESOLVE_BINARY);
            return path == null || path.isBlank() ? null : path.strip();
        } catch (IOException e) {
            return null;
        }
    }

    private String resolveBinary(CommandRunner runner) {
        try {
            return tryResolve(runner);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private boolean isResponsive(CommandRunner runner, String binary) {
        try {
            runner.execute(ShellQuote.quote(binary) + " --version", VERSION_PROBE_TIMEOUT_SECONDS);
            return true;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
