package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.DevcontainerSeed;
import dev.orchard.core.model.LifecycleCommand;
import dev.orchard.harvest.DevcontainerParser;
import dev.orchard.vine.ShellQuote;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a built image and its config ask of the grove pod: the {@code devcontainer.metadata} label
 * merged as the devcontainer CLI merges it ({@code imageMetadata.ts}), plus the parts of
 * devcontainer.json the label does not carry. The label's last entry is devcontainer.json's own.
 *
 * @param containerUser name, number or {@code user:group}
 * @param env           the image's environment, then {@code containerEnv}
 */
record PodDevcontainer(
    String containerUser,
    String remoteUser,
    Map<String, String> env,
    Map<String, String> remoteEnv,
    String workspaceFolder,
    List<String> entrypoints,
    boolean overrideCommand,
    boolean init,
    Map<Hook, List<List<String>>> lifecycle,
    List<String> volumeMounts,
    List<String> tmpfsMounts,
    Long shmSizeBytes
) {

    enum Hook { ON_CREATE, UPDATE_CONTENT, POST_CREATE, POST_START }

    /** The parts of the image's OCI config that matter here. */
    record ImageConfig(List<String> env, String user, List<String> entrypointAndCmd) {}

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(.*?)}");
    private static final Pattern SIZE = Pattern.compile("(\\d+(?:\\.\\d+)?) ?(?:([kmgtp])i?)?b?", Pattern.CASE_INSENSITIVE);
    private static final JsonMapper JSON = JsonMapper.shared();
    private static final DevcontainerParser PARSER = new DevcontainerParser();

    /** One label entry; {@code feature} is null for the image's and devcontainer.json's own. */
    private record Entry(String feature, JsonNode json, DevcontainerSeed config) {}

    private record Mount(String type, String feature) {}

    /**
     * Each element is one metadata entry's commands, in the order to run them; the commands within an
     * element run in parallel.
     */
    List<List<String>> hooks(Hook hook) {
        return lifecycle.getOrDefault(hook, List.of());
    }

    static PodDevcontainer resolve(String metadataLabelJson, ImageConfig image, DevcontainerSeed seed,
                                   String devcontainerId, String defaultWorkspaceFolder) {
        if (seed.dockerComposeFile() != null) {
            throw unsupported("dockerComposeFile", null);
        }
        List<Entry> entries = entries(metadataLabelJson);
        for (Entry entry : entries) {
            if (Boolean.TRUE.equals(entry.config().privileged())) {
                throw unsupported("privileged", entry.feature());
            }
            if (!entry.config().capAdd().isEmpty()) {
                throw unsupported("capAdd", entry.feature());
            }
            if (!entry.config().securityOpt().isEmpty()) {
                throw unsupported("securityOpt", entry.feature());
            }
        }

        Map<String, String> imageEnv = new LinkedHashMap<>();
        image.env().forEach(variable -> putVariable(imageEnv, variable));

        String folder = seed.workspaceFolder() == null || seed.workspaceFolder().isBlank()
            ? defaultWorkspaceFolder
            : substitute(seed.workspaceFolder(), devcontainerId, defaultWorkspaceFolder, null, imageEnv);
        Function<String, String> beforeContainer =
            value -> substitute(value, devcontainerId, defaultWorkspaceFolder, folder, imageEnv);

        Map<String, String> env = new LinkedHashMap<>(imageEnv);
        entries.forEach(entry -> entry.config().containerEnv()
            .forEach((name, value) -> env.put(name, beforeContainer.apply(value))));
        Long shmSize = runArgs(seed.runArgs(), beforeContainer, env);

        Function<String, String> inContainer =
            value -> substitute(value, devcontainerId, defaultWorkspaceFolder, folder, env);

        String containerUser = image.user() == null || image.user().isBlank() ? "root" : image.user();
        String remoteUser = null;
        boolean overrideCommand = true;
        boolean init = false;
        Map<String, String> remoteEnv = new LinkedHashMap<>();
        List<String> entrypoints = new ArrayList<>();
        Map<Hook, List<List<String>>> lifecycle = new EnumMap<>(Hook.class);
        Map<String, Mount> mounts = new LinkedHashMap<>();
        for (Entry entry : entries) {
            DevcontainerSeed config = entry.config();
            containerUser = lastSet(config.containerUser(), inContainer, containerUser);
            remoteUser = lastSet(config.remoteUser(), inContainer, remoteUser);
            if (config.overrideCommand() != null) {
                overrideCommand = config.overrideCommand();
            }
            init |= Boolean.TRUE.equals(config.init());
            // The raw node, not the parsed config: a null value unsets the variable.
            entry.json().path("remoteEnv").properties().forEach(variable -> {
                if (variable.getValue().isNull()) {
                    remoteEnv.remove(variable.getKey());
                } else {
                    remoteEnv.put(variable.getKey(), inContainer.apply(variable.getValue().asString()));
                }
            });
            String entrypoint = entry.json().path("entrypoint").asString("");
            if (!entrypoint.isBlank()) {
                entrypoints.add(inContainer.apply(entrypoint));
            }
            addHook(lifecycle, Hook.ON_CREATE, config.onCreateCommand(), inContainer);
            addHook(lifecycle, Hook.UPDATE_CONTENT, config.updateContentCommand(), inContainer);
            addHook(lifecycle, Hook.POST_CREATE, config.postCreateCommand(), inContainer);
            addHook(lifecycle, Hook.POST_START, config.postStartCommand(), inContainer);
            for (String mount : config.mounts()) {
                addMount(mounts, inContainer.apply(mount), entry.feature());
            }
        }

        List<String> volumes = new ArrayList<>();
        List<String> tmpfs = new ArrayList<>();
        mounts.forEach((target, mount) -> {
            switch (mount.type()) {
                case "volume" -> volumes.add(target);
                case "tmpfs" -> tmpfs.add(target);
                default -> throw unsupported("mounts (type " + mount.type() + " at " + target + ")", mount.feature());
            }
        });

        return new PodDevcontainer(containerUser, remoteUser != null ? remoteUser : containerUser,
            Collections.unmodifiableMap(env), Collections.unmodifiableMap(remoteEnv), folder,
            List.copyOf(entrypoints), overrideCommand, init, Collections.unmodifiableMap(lifecycle),
            List.copyOf(volumes), List.copyOf(tmpfs), shmSize);
    }

    private static List<Entry> entries(String label) {
        if (label == null || label.isBlank()) {
            return List.of();
        }
        JsonNode root;
        try {
            root = JSON.readTree(label);
        } catch (JacksonException e) {
            throw unreadable();
        }
        List<Entry> entries = new ArrayList<>();
        for (JsonNode node : root.isArray() ? root : List.of(root)) {
            if (!node.isObject()) {
                throw unreadable();
            }
            String id = node.path("id").asString("");
            DevcontainerSeed config = PARSER.parseJson(node.toString()).orElseThrow(PodDevcontainer::unreadable);
            entries.add(new Entry(id.isEmpty() ? null : id, node, config));
        }
        return entries;
    }

    private static String lastSet(String value, Function<String, String> substitution, String previous) {
        if (value == null) {
            return previous;
        }
        String substituted = substitution.apply(value);
        return substituted.isBlank() ? previous : substituted;
    }

    private static void addHook(Map<Hook, List<List<String>>> lifecycle, Hook hook, LifecycleCommand command,
                                Function<String, String> substitution) {
        List<List<String>> steps = switch (command) {
            case null -> List.of();
            case LifecycleCommand.Sequential sequential -> List.of(sequential.args());
            case LifecycleCommand.Parallel parallel -> List.copyOf(parallel.steps().values());
        };
        // One argument is a shell command line; several are an argv, which the shell must not re-split.
        List<String> commands = steps.stream()
            .map(args -> args.stream().map(substitution).toList())
            .map(args -> args.size() == 1 ? args.getFirst() : ShellQuote.join(args))
            .filter(line -> !line.isBlank())
            .toList();
        if (!commands.isEmpty()) {
            lifecycle.computeIfAbsent(hook, key -> new ArrayList<>()).add(commands);
        }
    }

    /** Keyed by target, so a later mount replaces an earlier one. */
    private static void addMount(Map<String, Mount> mounts, String mount, String feature) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String field : mount.split(",")) {
            putVariable(fields, field);
        }
        String target = fields.getOrDefault("target", fields.getOrDefault("dst", fields.get("destination")));
        if (target == null || target.isBlank()) {
            throw unsupported("mounts (no target)", feature);
        }
        mounts.remove(target);
        mounts.put(target, new Mount(fields.getOrDefault("type", "volume"), feature));
    }

    /** Adds the {@code --env} values to {@code env} and returns the last {@code --shm-size}, if any. */
    private static Long runArgs(List<String> runArgs, Function<String, String> substitution, Map<String, String> env) {
        Long shmSize = null;
        for (var args = runArgs.iterator(); args.hasNext();) {
            String arg = args.next();
            String flag;
            String value = null;
            if (arg.startsWith("-e") && arg.length() > 2) {
                flag = "-e";
                value = arg.substring(arg.charAt(2) == '=' ? 3 : 2);
            } else {
                int equals = arg.indexOf('=');
                flag = equals < 0 ? arg : arg.substring(0, equals);
                if (equals >= 0) {
                    value = arg.substring(equals + 1);
                }
            }
            if (!List.of("--env", "-e", "--shm-size").contains(flag)) {
                throw unsupported("runArgs " + flag, null);
            }
            if (value == null) {
                if (!args.hasNext()) {
                    throw unsupported("runArgs " + flag + " without a value", null);
                }
                value = args.next();
            }
            value = substitution.apply(value);
            if (flag.equals("--shm-size")) {
                shmSize = bytes(value);
            } else if (value.indexOf('=') > 0) {
                putVariable(env, value);
            } else {
                // Docker would copy the variable from the host, and a pod has none.
                throw unsupported("runArgs " + flag + " " + value + " without a value", null);
            }
        }
        return shmSize;
    }

    private static long bytes(String size) {
        Matcher matcher = SIZE.matcher(size);
        if (!matcher.matches()) {
            throw unsupported("runArgs --shm-size " + size, null);
        }
        String unit = matcher.group(2);
        int power = unit == null ? 0 : "kmgtp".indexOf(Character.toLowerCase(unit.charAt(0))) + 1;
        return (long) (Double.parseDouble(matcher.group(1)) * (1L << 10 * power));
    }

    private static void putVariable(Map<String, String> variables, String assignment) {
        int equals = assignment.indexOf('=');
        if (equals > 0) {
            variables.put(assignment.substring(0, equals), assignment.substring(equals + 1));
        }
    }

    /**
     * The CLI's {@code variableSubstitution.ts}. A pod grove has no host, so {@code ${localEnv:…}} reads
     * as unset. Unknown variables, such as the shell's own, are left as written.
     *
     * @param defaultFolder where the workspace is cloned; its name is the local folder's name
     * @param folder        {@code ${containerWorkspaceFolder}}, or null while that is being worked out
     */
    private static String substitute(String value, String devcontainerId, String defaultFolder, String folder,
                                     Map<String, String> containerEnv) {
        return VARIABLE.matcher(value).replaceAll((MatchResult match) -> {
            String[] parts = match.group(1).split(":");
            String replacement = switch (parts.length == 0 ? "" : parts[0]) {
                case "devcontainerId" -> devcontainerId;
                case "containerWorkspaceFolder" -> folder;
                case "containerWorkspaceFolderBasename" -> folder == null ? null : basename(folder);
                case "localWorkspaceFolderBasename" -> basename(defaultFolder);
                case "containerEnv" -> lookup(containerEnv, parts);
                case "localEnv", "env" -> lookup(Map.of(), parts);
                default -> null;
            };
            return Matcher.quoteReplacement(replacement != null ? replacement : match.group());
        });
    }

    /** {@code parts} is {@code [variable, name, default?]}; unset with no default reads as empty. */
    private static String lookup(Map<String, String> variables, String[] parts) {
        if (parts.length < 2) {
            return null;
        }
        return variables.getOrDefault(parts[1], parts.length > 2 ? parts[2] : "");
    }

    private static String basename(String folder) {
        return Objects.toString(Path.of(folder).getFileName(), "");
    }

    private static UnsupportedDevcontainerException unsupported(String property, String feature) {
        String asker = feature == null ? "" : " (asked for by feature " + feature + ")";
        return new UnsupportedDevcontainerException(property + " is not supported on Kubernetes groves" + asker);
    }

    private static UnsupportedDevcontainerException unreadable() {
        return new UnsupportedDevcontainerException("devcontainer.metadata label cannot be read");
    }
}
