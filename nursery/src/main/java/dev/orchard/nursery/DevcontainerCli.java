package dev.orchard.nursery;

import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ContainerLabels;
import dev.orchard.vine.ExecTarget;
import dev.orchard.vine.ShellQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Drives {@code @devcontainers/cli} through the {@link CommandRunner} of an {@link ExecTarget}.
 *
 * <p>The CLI's stdout (with {@code --log-format json}) is a stream of JSON objects, one per
 * line. Each log line has a {@code type} field; the terminal line has an {@code outcome}
 * field. We parse the outcome line for the result and pass every line through to a
 * Consumer for callers who want to derive progress events.
 */
public class DevcontainerCli {

    private static final Logger log = LoggerFactory.getLogger(DevcontainerCli.class);
    private static final ObjectMapper mapper = JsonMapper.builder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build();

    record Outcome(String outcome) {
        boolean isSuccess() {
            return "success".equals(outcome);
        }
    }

    private final DevcontainerCliConfig config;

    public DevcontainerCli(DevcontainerCliConfig config) {
        this.config = config;
    }

    /**
     * Runs {@code devcontainer up} against the target's workspace via its runner, using the
     * target's container runtime and labelling the container with the target's id. Each CLI
     * JSON log line is fed to {@code rawLineConsumer} as it arrives; phase-transition events
     * are derived by the caller (FruitGrower).
     *
     * @return the parsed {@link DevcontainerCliResult} (outcome=success line).
     * @throws DevcontainerCliException on outcome=error or a missing outcome line.
     */
    public DevcontainerCliResult up(ExecTarget target, UUID fruitId, String containerName,
                                    Consumer<String> rawLineConsumer)
            throws IOException, InterruptedException {
        CommandRunner runner = target.runner();
        Optional<String> overrideConfig = gatewayHostsOverride(target);
        try {
            String cmd = "devcontainer up"
                + " --workspace-folder " + ShellQuote.quote(target.workspacePath())
                + overrideConfig.map(path -> " --config " + ShellQuote.quote(path)).orElse("")
                + " --log-format json"
                + " --skip-post-attach"
                + " --remove-existing-container"
                + dockerPathArgs(target)
                + composePathArg(target)
                + lookupLabelArgs(target, fruitId)
                + " --id-label " + ShellQuote.quote("orchard.fruit.name=" + containerName);

            AtomicReference<String> outcomeLine = new AtomicReference<>();
            runner.executeStreaming(cmd, line -> {
                rawLineConsumer.accept(line);
                if (isOutcomeLine(line)) {
                    outcomeLine.set(line);
                }
            }, config.upTimeoutSeconds());

            if (outcomeLine.get() == null) {
                throw new DevcontainerCliException(new CliError(
                    "no outcome line", "devcontainer up emitted no result JSON — possible CLI crash",
                    null, null, null, null));
            }

            if (!mapper.readValue(outcomeLine.get(), Outcome.class).isSuccess()) {
                throw new DevcontainerCliException(mapper.readValue(outcomeLine.get(), CliError.class));
            }
            return mapper.readValue(outcomeLine.get(), DevcontainerCliResult.class);
        } finally {
            overrideConfig.ifPresent(path -> {
                try {
                    runner.execute("rm -f " + ShellQuote.quote(path), config.execTimeoutSeconds());
                } catch (IOException | InterruptedException ignored) {
                    // Best effort: a leftover override file is inert next to the repo's config.
                }
            });
        }
    }

    /** Host aliases an in-grove daemon dials the gateway by, injected as {@code --add-host} run args. */
    static final List<String> GATEWAY_HOST_ENTRIES = List.of(
        "host.docker.internal:host-gateway", "host.containers.internal:host-gateway");

    private static final String OVERRIDE_CONFIG_NAME = ".orchard-acorn-devcontainer.json";

    /**
     * For an engine container, writes a copy of the workspace's devcontainer.json with the
     * gateway host aliases merged into {@code runArgs}, next to the original, and returns its
     * path for {@code --config}. The CLI has no {@code --add-host} option of its own, and
     * {@code runArgs} is how an image-based devcontainer carries create-time flags; placing the
     * override beside the original keeps relative paths (build contexts, features) resolving as
     * they did. Any failure — no config found, unparseable JSONC, unwritable workspace — logs and
     * returns empty, so provisioning proceeds exactly as before (acorn then reports the gateway
     * unreachable instead of the grove failing to plant).
     */
    private Optional<String> gatewayHostsOverride(ExecTarget target) {
        if (target.runtime() == null) {
            return Optional.empty();
        }
        String workspace = target.workspacePath();
        List<String> candidates = List.of(
            workspace + "/.devcontainer/devcontainer.json",
            workspace + "/.devcontainer.json");
        for (String candidate : candidates) {
            Optional<String> content = target.runner().readFile(candidate);
            if (content.isEmpty()) {
                continue;
            }
            try {
                ObjectNode root = (ObjectNode) mapper.readTree(stripJsonComments(content.get()));
                ArrayNode runArgs = runArgsArray(root).orElse(null);
                if (runArgs == null) {
                    log.warn("devcontainer.json at {} has a non-array runArgs; not injecting gateway hosts", candidate);
                    return Optional.empty();
                }
                for (String entry : GATEWAY_HOST_ENTRIES) {
                    if (!runArgsHas(runArgs, entry)) {
                        runArgs.add("--add-host");
                        runArgs.add(entry);
                    }
                }
                String overridePath = candidate.substring(0, candidate.lastIndexOf('/') + 1) + OVERRIDE_CONFIG_NAME;
                byte[] json = mapper.writeValueAsBytes(root);
                target.runner().execute("cat > " + ShellQuote.quote(overridePath), json, config.execTimeoutSeconds());
                log.debug("Injected gateway host aliases into devcontainer run args via {}", overridePath);
                return Optional.of(overridePath);
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                log.warn("Could not inject gateway host aliases from {}: {}", candidate, e.getMessage());
                return Optional.empty();
            } catch (RuntimeException e) {
                log.warn("Could not parse {} to inject gateway host aliases: {}", candidate, e.getMessage());
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static Optional<ArrayNode> runArgsArray(ObjectNode root) {
        var existing = root.get("runArgs");
        if (existing == null) {
            return Optional.of(root.putArray("runArgs"));
        }
        return existing instanceof ArrayNode array ? Optional.of(array) : Optional.empty();
    }

    private static boolean runArgsHas(ArrayNode runArgs, String entry) {
        for (var node : runArgs) {
            if (node.isString() && node.stringValue().contains(entry)) {
                return true;
            }
        }
        return false;
    }

    /** Removes {@code //} and block comments outside strings; devcontainer.json is JSONC. */
    static String stripJsonComments(String json) {
        StringBuilder out = new StringBuilder(json.length());
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                out.append(c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
            } else if (c == '/' && i + 1 < json.length() && json.charAt(i + 1) == '/') {
                while (i < json.length() && json.charAt(i) != '\n') {
                    i++;
                }
                if (i < json.length()) {
                    out.append('\n');
                }
            } else if (c == '/' && i + 1 < json.length() && json.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < json.length() && !(json.charAt(i) == '*' && json.charAt(i + 1) == '/')) {
                    i++;
                }
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * Runs {@code devcontainer run-user-commands} against an existing container, as the remote user
     * in the workspace folder with variable substitution, exactly as {@code up} ran them. The CLI's
     * markers skip create-time hooks already run in this container and rerun {@code postStartCommand}
     * once per container start. {@code postAttachCommand} is skipped, as it is for {@code up}.
     *
     * @throws DevcontainerCliException on outcome=error or a missing outcome line
     * @throws IOException if the CLI exits non-zero
     */
    public void runUserCommands(ExecTarget target, String containerId)
            throws IOException, InterruptedException {
        String cmd = "devcontainer run-user-commands"
            + " --workspace-folder " + ShellQuote.quote(target.workspacePath())
            + " --container-id " + ShellQuote.quote(containerId)
            + " --log-format json"
            + " --skip-post-attach"
            + dockerPathArgs(target);
        String output = target.runner().execute(cmd, config.upTimeoutSeconds());
        String outcomeLine = null;
        for (String line : output.split("\n")) {
            if (isOutcomeLine(line)) {
                outcomeLine = line;
            }
        }
        if (outcomeLine == null) {
            throw new DevcontainerCliException(new CliError(
                "no outcome line", "devcontainer run-user-commands emitted no result JSON — possible CLI crash",
                null, containerId, null, null));
        }
        if (!mapper.readValue(outcomeLine, Outcome.class).isSuccess()) {
            CliError error = mapper.readValue(outcomeLine, CliError.class);
            throw new DevcontainerCliException(error.containerId() != null ? error : new CliError(
                error.message(), error.description(), error.disallowedFeatureId(),
                containerId, error.didStopContainer(), error.learnMoreUrl()));
        }
    }

    /**
     * Run a command inside the fruit's container as its remote user and return its stdout.
     *
     * <p>The user env probe is off: the CLI would otherwise read the remote user's login
     * environment and repeat every variable as {@code -e NAME=value} on the engine's exec command
     * line, which would expose delivered secrets in the host's process list.
     */
    public String exec(ExecTarget target, UUID fruitId, String command) throws IOException, InterruptedException {
        String cmd = "devcontainer exec --workspace-folder " + ShellQuote.quote(target.workspacePath())
            + dockerPathArgs(target) + lookupLabelArgs(target, fruitId) + " --default-user-env-probe none"
            + " -- /bin/sh -c " + ShellQuote.quote(command);
        return target.runner().execute(cmd, config.execTimeoutSeconds());
    }

    /** Fetch the actual container name post-up so {@code Fruit.containerName()} reflects reality. */
    public String inspectContainerName(ExecTarget target, String containerId) throws IOException, InterruptedException {
        String name = target.runner()
            .execute(target.runtime().cli() + " inspect " + ShellQuote.quote(containerId) + " --format '{{.Name}}'")
            .trim();
        // inspect returns "/name" with a leading slash; strip it.
        return name.startsWith("/") ? name.substring(1) : name;
    }

    /**
     * The outcome line is the only one with an "outcome" key (matched as a JSON key prefix to avoid
     * false positives on log messages that mention "outcome" in a value).
     */
    private static boolean isOutcomeLine(String line) {
        return line.contains("\"outcome\":\"");
    }

    private static String lookupLabelArgs(ExecTarget target, UUID fruitId) {
        return " --id-label " + ShellQuote.quote("orchard.fruit.id=" + fruitId)
            + " --id-label " + ShellQuote.quote(ContainerLabels.label(target.targetId()));
    }

    private static String dockerPathArgs(ExecTarget target) {
        return target.runtime() == ContainerRuntime.PODMAN ? " --docker-path " + target.runtime().cli() : "";
    }

    private static String composePathArg(ExecTarget target) throws InterruptedException {
        if (target.runtime() != ContainerRuntime.PODMAN) {
            return "";
        }
        try {
            String found = target.runner().execute("command -v podman-compose");
            return found != null && !found.isBlank() ? " --docker-compose-path podman-compose" : "";
        } catch (IOException notInstalled) {
            return "";
        }
    }

    public static class DevcontainerCliException extends RuntimeException {
        private final CliError error;
        public DevcontainerCliException(CliError error) {
            super(error.description() != null ? error.description() : error.message());
            this.error = error;
        }
        public CliError error() { return error; }
    }
}
