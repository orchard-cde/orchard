package org.orchard.apiary.adapter;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.orchard.apiary.BeeKeeper;
import org.orchard.apiary.BeeProvisioningException;
import org.orchard.core.model.Bee;
import org.orchard.core.model.BeeHealth;
import org.orchard.core.model.BeeSpec;
import org.orchard.core.model.BeeType;
import org.orchard.vine.CommandRunner;
import org.orchard.vine.ShellQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
    private static final long INSTALL_TIMEOUT_SECONDS = 600;
    private static final long CONFIG_WRITE_TIMEOUT_SECONDS = 60;
    private static final String INSTALL_DIR_BIN = "$HOME/.local/bin/claude";
    private static final String RESOLVE_BINARY =
        "command -v claude || { test -x \"" + INSTALL_DIR_BIN + "\" && echo \"" + INSTALL_DIR_BIN + "\"; }";
    private static final String KEY_DIR = "$HOME/.orchard/claude-code";
    private static final String KEY_FILE = KEY_DIR + "/api-key";
    private static final String SETTINGS_FILE = "$HOME/.claude/settings.json";
    private static final Pattern VERSION_PATTERN =
        Pattern.compile("^(stable|latest|[0-9]+\\.[0-9]+\\.[0-9]+(-\\S+)?)$");
    private static final JsonMapper MAPPER = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();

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
                deliverApiKey(bee, spec, runner);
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
        String mode = spec.configOverrides().get("mode");
        if (mode != null && !"interactive".equalsIgnoreCase(mode.strip())) {
            throw new BeeProvisioningException("Claude Code bee " + bee.id()
                + " supports only mode 'interactive', got '" + mode + "'");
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
        String script = "/tmp/claude-code-install.sh";
        String command = "curl -fsSL " + INSTALL_SCRIPT_URL + " -o " + script
            + " && bash " + script + (version == null ? "" : " " + ShellQuote.quote(version));
        runner.execute(command, INSTALL_TIMEOUT_SECONDS);
        if (tryResolve(runner) == null) {
            throw new BeeProvisioningException("Claude Code install finished for bee " + bee.id()
                + " but no claude binary was found on PATH or at ~/.local/bin/claude");
        }
    }

    private void deliverApiKey(Bee bee, BeeSpec spec, CommandRunner runner)
            throws IOException, InterruptedException {
        String configured = spec.configOverrides().get("ANTHROPIC_API_KEY");
        String key = configured == null ? "" : configured.strip();
        if (key.isEmpty()) {
            return;
        }
        String homeOutput = runner.execute("printf %s \"$HOME\"");
        if (homeOutput == null || homeOutput.isBlank()) {
            throw new BeeProvisioningException("Could not determine the home directory for bee " + bee.id());
        }
        String home = homeOutput.strip();
        ObjectNode settings = parseSettings(bee, runner.execute("if [ -e " + dq(SETTINGS_FILE) + " ]; then cat " + dq(SETTINGS_FILE) + "; fi"));

        String helper = "cat " + ShellQuote.quote(KEY_FILE.replace("$HOME", home));
        JsonNode previous = settings.get("apiKeyHelper");
        if (previous != null && !helper.equals(previous.asText())) {
            log.info("Replacing apiKeyHelper in {} for bee {}", SETTINGS_FILE, bee.id());
        }
        settings.put("apiKeyHelper", helper);

        try {
            String writeKey = "umask 077 && mkdir -p " + dq(KEY_DIR) + " && chmod 700 " + dq(KEY_DIR)
                + " && rm -f " + dq(KEY_FILE) + " && cat > " + dq(KEY_FILE) + " && chmod 600 " + dq(KEY_FILE);
            writeWithStdin(bee, runner, writeKey, key.getBytes(StandardCharsets.UTF_8));

            String temp = dq(SETTINGS_FILE + ".orchard-tmp");
            String writeSettings = "mkdir -p \"$HOME/.claude\" && cat > " + temp
                + " && cat " + temp + " > " + dq(SETTINGS_FILE) + " && rm -f " + temp;
            byte[] settingsBytes = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(settings);
            writeWithStdin(bee, runner, writeSettings, settingsBytes);
        } catch (IOException | RuntimeException | InterruptedException e) {
            removeKeyFile(runner);
            throw e;
        }
    }

    private ObjectNode parseSettings(Bee bee, String content) {
        if (content == null || content.isBlank()) {
            return MAPPER.createObjectNode();
        }
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(content);
        } catch (IOException e) {
            throw new BeeProvisioningException("Cannot merge the API key for bee " + bee.id() + ": "
                + SETTINGS_FILE + " is not valid JSON");
        }
        if (parsed == null || !parsed.isObject()) {
            throw new BeeProvisioningException("Cannot merge the API key for bee " + bee.id() + ": "
                + SETTINGS_FILE + " is not a JSON object");
        }
        return (ObjectNode) parsed;
    }

    private void writeWithStdin(Bee bee, CommandRunner runner, String command, byte[] stdin)
            throws IOException, InterruptedException {
        try {
            runner.execute(command, stdin, CONFIG_WRITE_TIMEOUT_SECONDS);
        } catch (UnsupportedOperationException e) {
            throw new BeeProvisioningException("The command runner for bee " + bee.id()
                + " cannot feed stdin, so the Anthropic API key cannot be delivered", e);
        }
    }

    private void removeKeyFile(CommandRunner runner) {
        try {
            runner.execute("rm -f " + dq(KEY_FILE));
        } catch (IOException | RuntimeException e) {
            log.warn("Could not remove the Claude Code API key file after a failed write");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String dq(String path) {
        return "\"" + path + "\"";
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
            runner.execute(ShellQuote.quote(binary) + " --version", 5);
            return true;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
