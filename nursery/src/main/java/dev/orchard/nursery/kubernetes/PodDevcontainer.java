package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.DevcontainerSeed;
import dev.orchard.core.model.DevfileSeed;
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
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What a built image and its config ask of the grove pod: the {@code devcontainer.metadata} label
 * merged as the devcontainer CLI merges it ({@code imageMetadata.ts}), plus the parts of
 * devcontainer.json the label does not carry. The label's last entry is devcontainer.json's own.
 *
 * <p>{@code remoteEnv} and {@code unsetEnv} are for a POSIX shell script: write
 * {@code export NAME=value} for each {@code remoteEnv} entry, in map order, then {@code unset NAME} for
 * each {@code unsetEnv} name. Every name is a shell identifier. Every value is already a complete shell
 * word, to be written verbatim and never quoted again: single-quoted literals, and {@code "${NAME-}"} or
 * {@code "${NAME-default}"} where {@code ${containerEnv:NAME}} names a variable that neither the image
 * nor {@code containerEnv} sets, for the shell to expand.
 *
 * <p>Nothing a pod cannot give fails a plant or reaches the pod: it is left out and named in
 * {@code ignored}, as is a name no shell can hold.
 *
 * @param containerUser name, number or {@code user:group}
 * @param env           the image's environment, then {@code containerEnv}
 * @param imageCommand  the image's entrypoint and command, run when not overridden
 * @param ignored       each thing left out, with the feature that asked for it
 */
record PodDevcontainer(
    String containerUser,
    String remoteUser,
    Map<String, String> env,
    Map<String, String> remoteEnv,
    List<String> unsetEnv,
    String workspaceFolder,
    List<String> entrypoints,
    boolean overrideCommand,
    boolean init,
    Map<Hook, List<List<String>>> lifecycle,
    List<VolumeMount> volumeMounts,
    List<String> tmpfsMounts,
    Long shmSizeBytes,
    List<String> imageCommand,
    List<String> ignored
) {

    private static final String DEVFILE_WORKSPACE = "/projects";

    record VolumeMount(String target, boolean readOnly) {}

    enum Hook { ON_CREATE, UPDATE_CONTENT, POST_CREATE, POST_START }

    /** The parts of the image's OCI config that matter here. */
    record ImageConfig(List<String> env, String user, List<String> entrypointAndCmd) {}

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(.*?)}");
    private static final Pattern SIZE = Pattern.compile("(\\d+(?:\\.\\d+)?) ?(?:([kmgtp])i?)?b?", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Set<String> MOUNT_FIELDS =
        Set.of("type", "source", "target", "readonly", "consistency", "external");
    private static final JsonMapper JSON = JsonMapper.shared();
    private static final DevcontainerParser PARSER = new DevcontainerParser();

    /** One label entry; {@code feature} is null for the image's and devcontainer.json's own. */
    private record Entry(String feature, JsonNode json, DevcontainerSeed config) {}

    private record Mount(String type, boolean readOnly, String feature) {}

    /**
     * Each element is one metadata entry's commands, in the order to run them; the commands within an
     * element run in parallel.
     */
    List<List<String>> hooks(Hook hook) {
        return lifecycle.getOrDefault(hook, List.of());
    }

    static PodDevcontainer resolve(String metadataLabelJson, ImageConfig image, DevcontainerSeed seed,
                                   String devcontainerId, String defaultWorkspaceFolder) {
        Set<String> ignored = new LinkedHashSet<>();
        if (Boolean.TRUE.equals(seed.privileged())) {
            ignored.add(named("privileged", null));
        }
        if (!seed.capAdd().isEmpty()) {
            ignored.add(named("capAdd", null));
        }
        if (!seed.securityOpt().isEmpty()) {
            ignored.add(named("securityOpt", null));
        }
        List<Entry> entries = entries(metadataLabelJson);
        entries.forEach(entry -> check(entry, ignored));

        Map<String, String> imageEnv = new LinkedHashMap<>();
        image.env().forEach(variable -> putVariable(imageEnv, variable));

        String asked = seed.workspaceFolder() == null || seed.workspaceFolder().isBlank()
            ? defaultWorkspaceFolder
            : substitute(seed.workspaceFolder(), devcontainerId, defaultWorkspaceFolder, null, imageEnv);
        // Compose's default, and nothing can be mounted over the whole filesystem.
        if (asked.equals("/")) {
            ignored.add("workspaceFolder /");
        }
        String folder = asked.equals("/") ? defaultWorkspaceFolder : asked;
        if (seed.workspaceMount() != null) {
            ignored.add("workspaceMount");
        }
        Function<String, String> beforeContainer =
            value -> substitute(value, devcontainerId, defaultWorkspaceFolder, folder, imageEnv);

        Map<String, String> env = new LinkedHashMap<>(imageEnv);
        for (Entry entry : entries) {
            entry.config().containerEnv().forEach((name, value) -> {
                if (isName("containerEnv", name, entry.feature(), ignored)) {
                    env.put(name, beforeContainer.apply(value));
                }
            });
        }
        Long shmSize = runArgs(seed.runArgs(), beforeContainer, env, ignored);

        Function<String, String> inContainer =
            value -> substitute(value, devcontainerId, defaultWorkspaceFolder, folder, env);
        for (String mount : seed.mounts()) {
            unlessUnsupported(ignored, () ->
                requireMountType(mount(mountFields(inContainer.apply(mount), null), null).type(), null));
        }

        String containerUser = image.user() == null || image.user().isBlank() ? "root" : image.user();
        String remoteUser = null;
        boolean overrideCommand = true;
        boolean init = false;
        Map<String, String> remoteEnv = new LinkedHashMap<>();
        Set<String> unsetEnv = new LinkedHashSet<>();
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
                String name = variable.getKey();
                if (!isName("remoteEnv", name, entry.feature(), ignored)) {
                    return;
                }
                if (variable.getValue().isNull()) {
                    remoteEnv.remove(name);
                    unsetEnv.add(name);
                } else {
                    unlessUnsupported(ignored, () -> {
                        remoteEnv.put(name, shellWord(variable.getValue().asString(), env, inContainer));
                        unsetEnv.remove(name);
                    });
                }
            });
            String entrypoint = entry.json().path("entrypoint").asString("");
            if (!entrypoint.isBlank()) {
                entrypoints.add(inContainer.apply(entrypoint));
            }
            addHook(lifecycle, Hook.ON_CREATE, entry.json().path("onCreateCommand"), inContainer);
            addHook(lifecycle, Hook.UPDATE_CONTENT, entry.json().path("updateContentCommand"), inContainer);
            addHook(lifecycle, Hook.POST_CREATE, entry.json().path("postCreateCommand"), inContainer);
            addHook(lifecycle, Hook.POST_START, entry.json().path("postStartCommand"), inContainer);
            JsonNode declared = entry.json().path("mounts");
            // Not an array was reported by check; iterating it would read an object's values as mounts.
            for (JsonNode node : declared.isArray() ? declared : List.<JsonNode>of()) {
                unlessUnsupported(ignored, () -> {
                    Map<String, String> fields = node.isString()
                        ? mountFields(inContainer.apply(node.asString()), entry.feature())
                        : mountFields(node, inContainer, entry.feature());
                    Mount mount = mount(fields, entry.feature());
                    // Keyed by target, so a later mount replaces an earlier one and takes its position.
                    String target = fields.get("target");
                    mounts.remove(target);
                    mounts.put(target, mount);
                });
            }
        }

        List<VolumeMount> volumes = new ArrayList<>();
        List<String> tmpfs = new ArrayList<>();
        mounts.forEach((target, mount) -> unlessUnsupported(ignored, () -> {
            requireMountType(mount.type(), mount.feature());
            if (mount.type().equals("tmpfs")) {
                tmpfs.add(target);
            } else {
                volumes.add(new VolumeMount(target, mount.readOnly()));
            }
        }));

        return new PodDevcontainer(containerUser, remoteUser != null ? remoteUser : containerUser,
            Collections.unmodifiableMap(env), Collections.unmodifiableMap(remoteEnv),
            List.copyOf(unsetEnv), folder,
            List.copyOf(entrypoints), overrideCommand, init, Collections.unmodifiableMap(lifecycle),
            List.copyOf(volumes), List.copyOf(tmpfs), shmSize,
            List.copyOf(image.entrypointAndCmd()), List.copyOf(ignored));
    }

    /**
     * A devfile's image run as container groves run it: the image's user, the devfile's environment as
     * written, the workspace at {@code /projects}, the image's {@code entrypoint} given
     * {@code sleep infinity}, and post-start. The image's {@code devcontainer.metadata} is not read.
     */
    static PodDevcontainer devfile(ImageConfig image, List<String> entrypoint, DevfileSeed seed) {
        Set<String> ignored = new LinkedHashSet<>();
        Map<String, String> env = new LinkedHashMap<>();
        image.env().forEach(variable -> putVariable(env, variable));
        seed.containerEnv().forEach((name, value) -> {
            if (isName("containerEnv", name, null, ignored)) {
                env.put(name, value);
            }
        });
        // The pod has the plot's size, as it has for a devcontainer.
        if (seed.memoryLimit() != null) {
            ignored.add("memoryLimit");
        }
        if (seed.cpuLimit() != null) {
            ignored.add("cpuLimit");
        }
        String user = image.user() == null || image.user().isBlank() ? "root" : image.user();
        Map<Hook, List<List<String>>> lifecycle = new EnumMap<>(Hook.class);
        List<String> postStart = commandLines(seed.postStartCommand());
        if (!postStart.isEmpty()) {
            lifecycle.put(Hook.POST_START, List.of(postStart));
        }
        return new PodDevcontainer(user, user, Collections.unmodifiableMap(env), Map.of(), List.of(),
            DEVFILE_WORKSPACE, List.of(), entrypoint.isEmpty(), false, Collections.unmodifiableMap(lifecycle),
            List.of(), List.of(), null,
            Stream.concat(entrypoint.stream(), Stream.of("sleep", "infinity")).toList(), List.copyOf(ignored));
    }

    /**
     * A parsed lifecycle command as shell lines, those of a parallel command in no order. The parsed form
     * keeps a string as one element, which is for the shell; more elements were an array, an argv.
     */
    static List<String> commandLines(LifecycleCommand command) {
        if (command == null) {
            return List.of();
        }
        List<List<String>> steps = switch (command) {
            case LifecycleCommand.Sequential sequential -> List.of(sequential.args());
            case LifecycleCommand.Parallel parallel -> List.copyOf(parallel.steps().values());
        };
        return steps.stream()
            .filter(step -> !step.isEmpty())
            .map(step -> step.size() == 1 ? step.getFirst() : ShellQuote.join(step))
            .toList();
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

    /**
     * Names what a pod cannot give, reading the raw JSON: the parser reads a wrong shape as empty,
     * which would pass without a word.
     */
    private static void check(Entry entry, Set<String> ignored) {
        JsonNode privileged = entry.json().path("privileged");
        if (isSet(privileged) && !(privileged.isBoolean() && !privileged.booleanValue())) {
            ignored.add(named("privileged", entry.feature()));
        }
        for (String property : List.of("capAdd", "securityOpt")) {
            JsonNode node = entry.json().path(property);
            if (isSet(node) && !(node.isArray() && node.isEmpty())) {
                ignored.add(named(property, entry.feature()));
            }
        }
        JsonNode mounts = entry.json().path("mounts");
        if (isSet(mounts) && !mounts.isArray()) {
            ignored.add(named("mounts (not an array)", entry.feature()));
        }
    }

    /** Runs {@code step}, leaving out and naming what it finds a pod cannot take. */
    private static void unlessUnsupported(Set<String> ignored, Runnable step) {
        try {
            step.run();
        } catch (UnsupportedDevcontainerException e) {
            ignored.add(e.getMessage());
        }
    }

    private static boolean isSet(JsonNode node) {
        return !node.isMissingNode() && !node.isNull();
    }

    private static String lastSet(String value, Function<String, String> substitution, String previous) {
        if (value == null) {
            return previous;
        }
        String substituted = substitution.apply(value);
        return substituted.isBlank() ? previous : substituted;
    }

    private static void addHook(Map<Hook, List<List<String>>> lifecycle, Hook hook, JsonNode command,
                                Function<String, String> substitution) {
        List<String> commands = new ArrayList<>();
        // The object form holds one command per property; a string or an array is one command.
        for (JsonNode step : command.isObject() ? command : List.of(command)) {
            if (step.isString()) {
                commands.add(substitution.apply(step.asString()));
            } else if (step.isArray()) {
                // An argv, which the shell must not re-split.
                commands.add(ShellQuote.join(step.valueStream()
                    .map(argument -> substitution.apply(argument.asString()))
                    .toList()));
            }
        }
        commands.removeIf(String::isBlank);
        if (!commands.isEmpty()) {
            lifecycle.computeIfAbsent(hook, key -> new ArrayList<>()).add(List.copyOf(commands));
        }
    }

    /** A {@code --mount} string. Anything docker might read differently from this is rejected. */
    private static Map<String, String> mountFields(String mount, String feature) {
        requirePlain(mount, feature);
        Map<String, String> fields = new LinkedHashMap<>();
        for (String field : mount.split(",", -1)) {
            int equals = field.indexOf('=');
            String key = equals < 0 ? field : field.substring(0, equals);
            if (equals < 0 && !key.equals("readonly") && !key.equals("ro")) {
                throw unsupported("mounts (field '" + key + "' without a value)", feature);
            }
            putMountField(fields, key, field.substring(equals + 1), feature);
        }
        return fields;
    }

    /** The object form of a mount. */
    private static Map<String, String> mountFields(JsonNode mount, Function<String, String> substitution,
                                                   String feature) {
        if (!mount.isObject()) {
            throw unsupported("mounts (neither a string nor an object)", feature);
        }
        Map<String, String> fields = new LinkedHashMap<>();
        mount.properties().forEach(field -> {
            if (!field.getValue().isString() && !field.getValue().isBoolean()) {
                throw unsupported("mounts (field '" + field.getKey() + "' is not a string)", feature);
            }
            String value = substitution.apply(field.getValue().asString());
            requirePlain(value, feature);
            if (value.indexOf(',') >= 0) {
                throw unsupported("mounts (comma in '" + field.getKey() + "')", feature);
            }
            putMountField(fields, field.getKey(), value, feature);
        });
        return fields;
    }

    private static void requirePlain(String text, String feature) {
        if (text.chars().anyMatch(c -> c == '"' || c == '\'' || c == '\n' || c == '\r')) {
            throw unsupported("mounts (quote or line break)", feature);
        }
    }

    private static void putMountField(Map<String, String> fields, String key, String value, String feature) {
        String name = switch (key) {
            case "src" -> "source";
            case "dst", "destination" -> "target";
            case "ro" -> "readonly";
            default -> key;
        };
        if (!MOUNT_FIELDS.contains(name)) {
            throw unsupported("mounts (field '" + key + "')", feature);
        }
        if (fields.put(name, value) != null) {
            throw unsupported("mounts (" + name + " given twice)", feature);
        }
    }

    private static Mount mount(Map<String, String> fields, String feature) {
        String target = fields.get("target");
        if (target == null || target.isBlank()) {
            throw unsupported("mounts (no target)", feature);
        }
        // Docker's values for the flag, which may also stand alone.
        String readOnly = fields.getOrDefault("readonly", "false");
        return new Mount(fields.getOrDefault("type", "volume"),
            !readOnly.equalsIgnoreCase("false") && !readOnly.equals("0"), feature);
    }

    private static void requireMountType(String type, String feature) {
        if (!type.equals("volume") && !type.equals("tmpfs")) {
            throw unsupported("mounts (type " + type + ")", feature);
        }
    }

    private static void requireName(String property, String name, String feature) {
        if (!NAME.matcher(name).matches()) {
            throw unsupported(property + " (name '" + name + "')", feature);
        }
    }

    private static boolean isName(String property, String name, String feature, Set<String> ignored) {
        unlessUnsupported(ignored, () -> requireName(property, name, feature));
        return NAME.matcher(name).matches();
    }

    /**
     * A {@code remoteEnv} value as one shell word. {@code ${containerEnv:NAME}} for a variable known only
     * to the running container becomes a parameter expansion; everything else is single-quoted.
     */
    private static String shellWord(String value, Map<String, String> containerEnv,
                                    Function<String, String> substitution) {
        StringBuilder word = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        Matcher matcher = VARIABLE.matcher(value);
        int end = 0;
        while (matcher.find()) {
            literal.append(value, end, matcher.start());
            end = matcher.end();
            String[] parts = matcher.group(1).split(":");
            if (parts.length < 2 || !parts[0].equals("containerEnv") || containerEnv.containsKey(parts[1])) {
                literal.append(substitution.apply(matcher.group()));
                continue;
            }
            requireName("remoteEnv", parts[1], null);
            if (!literal.isEmpty()) {
                word.append(ShellQuote.quote(literal.toString()));
                literal.setLength(0);
            }
            // The default holds no '}': VARIABLE ends at the first one.
            String fallback = parts.length > 2 ? parts[2].replaceAll("[\\\\$\"`]", "\\\\$0") : "";
            word.append("\"${").append(parts[1]).append('-').append(fallback).append("}\"");
        }
        literal.append(value.substring(end));
        if (!literal.isEmpty() || word.isEmpty()) {
            word.append(ShellQuote.quote(literal.toString()));
        }
        return word.toString();
    }

    /** Build flags that ask BuildKit for what the build pod does not give. */
    private static final Set<String> BUILD_PERMISSIONS =
        Set.of("--allow", "--security-opt", "--cap-add", "--device", "--network");

    /**
     * {@code build.options} without those that ask for more than the build pod gives, each named in
     * {@code ignored}. A network of {@code default} or {@code none} asks for nothing.
     */
    static List<String> buildOptions(List<String> options, Set<String> ignored) {
        List<String> kept = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) {
            String option = options.get(i);
            int equals = option.indexOf('=');
            String flag = equals < 0 ? option : option.substring(0, equals);
            boolean separate = equals < 0 && BUILD_PERMISSIONS.contains(flag) && i + 1 < options.size();
            String value = separate ? options.get(++i) : option.substring(equals + 1);
            boolean refused = flag.equals("--privileged") || BUILD_PERMISSIONS.contains(flag)
                && !(flag.equals("--network") && (value.equals("default") || value.equals("none")));
            if (refused) {
                ignored.add(named("build.options " + flag, null));
            } else {
                kept.add(option);
                if (separate) {
                    kept.add(value);
                }
            }
        }
        return kept;
    }

    /**
     * Adds the {@code --env} values to {@code env} and returns the last {@code --shm-size}, if any. Every
     * other flag is ignored, with the value that follows it.
     */
    private static Long runArgs(List<String> runArgs, Function<String, String> substitution, Map<String, String> env,
                                Set<String> ignored) {
        Long shmSize = null;
        for (int i = 0; i < runArgs.size(); i++) {
            String arg = runArgs.get(i);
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
                ignored.add(named("runArgs " + flag, null));
                if (value == null && i + 1 < runArgs.size() && !runArgs.get(i + 1).startsWith("-")) {
                    i++;
                }
                continue;
            }
            if (value == null) {
                if (i + 1 == runArgs.size()) {
                    ignored.add(named("runArgs " + flag + " without a value", null));
                    continue;
                }
                value = runArgs.get(++i);
            }
            value = substitution.apply(value);
            if (flag.equals("--shm-size")) {
                Matcher size = SIZE.matcher(value);
                if (size.matches()) {
                    shmSize = bytes(size);
                } else {
                    ignored.add(named("runArgs --shm-size " + value, null));
                }
            } else if (value.indexOf('=') < 0) {
                // Docker would copy the variable from the host, and a pod has none.
                ignored.add(named("runArgs " + flag + " " + value + " without a value", null));
            } else if (isName("runArgs " + flag, value.substring(0, value.indexOf('=')), null, ignored)) {
                putVariable(env, value);
            }
        }
        return shmSize;
    }

    private static long bytes(Matcher matcher) {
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

    private static String named(String property, String feature) {
        return feature == null ? property : property + " (asked for by feature " + feature + ")";
    }

    private static UnsupportedDevcontainerException unsupported(String property, String feature) {
        return new UnsupportedDevcontainerException(named(property, feature));
    }

    private static UnsupportedDevcontainerException unreadable() {
        return new UnsupportedDevcontainerException("devcontainer.metadata label cannot be read");
    }
}
