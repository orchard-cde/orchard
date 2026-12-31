package dev.orchard.nursery;

import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ContainerLabels;
import dev.orchard.vine.ExecTarget;
import dev.orchard.vine.ShellQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.json.JsonReadFeature;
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

    /** devcontainer.json is JSONC. */
    private static final ObjectMapper jsonc = JsonMapper.builder()
        .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_TRAILING_COMMA)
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
     * @throws DevcontainerCliException on outcome=error, a missing outcome line, or a gateway host
     *                                  alias that is needed and could not be added.
     */
    public DevcontainerCliResult up(ExecTarget target, UUID fruitId, String containerName,
                                    Consumer<String> rawLineConsumer)
            throws IOException, InterruptedException {
        CommandRunner runner = target.runner();
        Optional<Override> override = gatewayHostOverride(target);
        try {
            String cmd = "devcontainer up"
                + " --workspace-folder " + ShellQuote.quote(target.workspacePath())
                + override.map(o -> " --override-config " + ShellQuote.quote(o.config())).orElse("")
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
            if (override.isPresent()) {
                remove(runner, override.get().directory());
            }
        }
    }

    /** The host alias an in-grove acorn daemon dials the gateway by on a docker engine. */
    static final String GATEWAY_HOST_ENTRY = "host.docker.internal:host-gateway";

    /**
     * Whether fruit containers grown on the target need the alias added: podman puts it in every
     * container's {@code /etc/hosts} itself, docker on Linux does not.
     */
    static boolean addsGatewayAlias(ExecTarget target) {
        return target.gatewayAlias() && target.runtime() == ContainerRuntime.DOCKER;
    }

    /** A temporary directory on the host holding the override config passed to {@code up}. */
    private record Override(String directory, String config) {}

    /**
     * Where the alias is needed, writes a full copy of the workspace's devcontainer.json that also
     * adds it, for {@code --override-config}. The CLI has no {@code --add-host} option of its own,
     * and keeps resolving relative paths against the original file. An image or Dockerfile config
     * gets it through {@code runArgs}; a compose config, which ignores {@code runArgs}, through one
     * more compose file setting {@code extra_hosts}.
     *
     * <p>Empty when no alias is needed, or when the container joins another container's network,
     * where docker refuses one. A grove that needs the alias and lacks it cannot reach the gateway,
     * so every other way of not adding it throws.
     *
     * @throws DevcontainerCliException if no config is readable, it cannot be merged, or the
     *                                  override cannot be written
     */
    private Optional<Override> gatewayHostOverride(ExecTarget target) throws InterruptedException {
        if (!addsGatewayAlias(target)) {
            return Optional.empty();
        }
        String workspace = target.workspacePath();
        for (String candidate : List.of(
                workspace + "/.devcontainer/devcontainer.json", workspace + "/.devcontainer.json")) {
            Optional<String> content = target.runner().readFile(candidate);
            if (content.isPresent()) {
                return writeOverride(target.runner(), candidate, content.get());
            }
        }
        throw gatewayAliasNotAdded(workspace, "it has no readable devcontainer.json");
    }

    private static DevcontainerCliException gatewayAliasNotAdded(String where, String reason) {
        return new DevcontainerCliException(new CliError("gateway host alias not added",
            "Could not add the gateway host alias " + GATEWAY_HOST_ENTRY + " to " + where + ": " + reason,
            null, null, null, null));
    }

    private Optional<Override> writeOverride(CommandRunner runner, String original, String content)
            throws InterruptedException {
        String directory = null;
        boolean written = false;
        try {
            ObjectNode root = (ObjectNode) jsonc.readTree(content);
            directory = runner.execute("mktemp -d", config.execTimeoutSeconds()).trim();
            if (directory.isEmpty()) {
                throw new IOException("mktemp -d printed nothing");
            }
            if (root.has("dockerComposeFile")) {
                if (!addComposeExtraHosts(runner, original, root, directory)) {
                    return Optional.empty();
                }
            } else if (!addRunArgs(original, root)) {
                return Optional.empty();
            }
            String path = directory + "/devcontainer.json";
            write(runner, path, mapper.writeValueAsBytes(root));
            written = true;
            return Optional.of(new Override(directory, path));
        } catch (DevcontainerCliException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw gatewayAliasNotAdded(original, e.getMessage());
        } finally {
            if (!written && directory != null && !directory.isEmpty()) {
                remove(runner, directory);
            }
        }
    }

    private boolean addRunArgs(String original, ObjectNode root) {
        var existing = root.get("runArgs");
        if (existing != null && !(existing instanceof ArrayNode)) {
            throw gatewayAliasNotAdded(original, "runArgs is not an array");
        }
        ArrayNode runArgs = existing == null ? root.putArray("runArgs") : (ArrayNode) existing;
        if (joinsContainerNetwork(runArgs)) {
            // docker refuses --add-host together with another container's network.
            log.warn("devcontainer.json at {} joins another container's network; not adding the gateway host",
                original);
            return false;
        }
        for (var node : runArgs) {
            if (node.isString() && node.stringValue().contains(GATEWAY_HOST_ENTRY)) {
                return true;
            }
        }
        runArgs.add("--add-host");
        runArgs.add(GATEWAY_HOST_ENTRY);
        return true;
    }

    /** {@code --network} or {@code --net}, as one argument or two, naming {@code container:...}. */
    private static boolean joinsContainerNetwork(ArrayNode runArgs) {
        String previous = "";
        for (var node : runArgs) {
            String arg = node.asString("");
            if (arg.startsWith("--network=container:") || arg.startsWith("--net=container:")
                    || (previous.equals("--network") || previous.equals("--net")) && arg.startsWith("container:")) {
                return true;
            }
            previous = arg;
        }
        return false;
    }

    private boolean addComposeExtraHosts(CommandRunner runner, String original, ObjectNode root, String directory)
            throws IOException, InterruptedException {
        var declared = root.get("dockerComposeFile");
        ArrayNode files = mapper.createArrayNode();
        if (declared instanceof ArrayNode array) {
            array.forEach(files::add);
        } else {
            files.add(declared);
        }
        var service = root.get("service");
        if (files.isEmpty() || service == null || !service.isString()) {
            throw gatewayAliasNotAdded(original, "it names no compose file and service");
        }
        String owner = networkOwner(runner, original, files, service.stringValue());
        if (owner == null) {
            return false;
        }
        ObjectNode compose = mapper.createObjectNode();
        compose.putObject("services").putObject(owner).putArray("extra_hosts").add(GATEWAY_HOST_ENTRY);
        String path = directory + "/compose.yml";
        write(runner, path, mapper.writeValueAsBytes(compose));
        files.add(path);
        root.set("dockerComposeFile", files);
        return true;
    }

    /**
     * The service whose {@code /etc/hosts} the devcontainer sees: docker refuses {@code extra_hosts}
     * on a service that joins another's network namespace ({@code network_mode: service:x}), so the
     * alias goes on the service that owns it. Null when that is a container outside the project.
     */
    private String networkOwner(CommandRunner runner, String original, ArrayNode files, String service)
            throws InterruptedException {
        String configDir = original.substring(0, original.lastIndexOf('/') + 1);
        StringBuilder command = new StringBuilder("docker compose");
        for (var file : files) {
            String name = file.stringValue();
            command.append(" -f ").append(ShellQuote.quote(name.startsWith("/") ? name : configDir + name));
        }
        try {
            var services = mapper.readTree(runner.execute(command + " config --format json",
                config.execTimeoutSeconds())).path("services");
            String owner = service;
            for (int hop = 0; hop <= services.size(); hop++) {
                String mode = services.path(owner).path("network_mode").asString("");
                if (mode.startsWith("container:")) {
                    log.warn("Compose service {} joins a container outside the project; not adding the gateway host",
                        owner);
                    return null;
                }
                if (!mode.startsWith("service:")) {
                    return owner;
                }
                owner = mode.substring("service:".length());
            }
            return owner;
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read the compose config of {}; adding the gateway host to {}: {}",
                original, service, e.getMessage());
            return service;
        }
    }

    private void write(CommandRunner runner, String path, byte[] content) throws IOException, InterruptedException {
        runner.execute("cat > " + ShellQuote.quote(path), content, config.execTimeoutSeconds());
    }

    private void remove(CommandRunner runner, String directory) {
        try {
            runner.execute("rm -rf " + ShellQuote.quote(directory), config.execTimeoutSeconds());
        } catch (IOException e) {
            log.warn("Could not remove {}: {}", directory, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
