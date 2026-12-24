package dev.orchard.harvest;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.AbstractConstruct;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads what one service of a compose project is built from, without a compose engine: its
 * {@code image} or {@code build}, over several files, {@code include} and {@code extends}. Everything else
 * of the project is named in {@link Service#ignored()}. There is no host environment: variables come from
 * the {@code .env} file beside the first compose file.
 */
public final class ComposeParser {

    /** @param dockerfile absolute; unused when {@code inline} is set */
    public record Build(Path context, Path dockerfile, String inline, String target, Map<String, String> args) {}

    /** At least one of {@code image} and {@code build} is set; {@code build} is what to build when it is. */
    public record Service(String image, Build build, List<String> ignored) {}

    private static final Set<String> BUILD_KEYS =
        Set.of("context", "dockerfile", "dockerfile_inline", "args", "target");
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
        .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
        .build();

    private final Function<Path, Optional<String>> reader;
    private final String name;
    private final Map<String, String> variables = new LinkedHashMap<>();
    private final Set<String> otherServices = new LinkedHashSet<>();
    private final Set<String> ignoredKeys = new LinkedHashSet<>();
    private final Set<String> ignoredTopLevel = new LinkedHashSet<>();

    /** The service's settings as merged so far. */
    private String image;
    private boolean builds;
    private Path context;
    private Path contextBase;
    private String dockerfile;
    private String inline;
    private String target;
    private final Map<String, String> args = new LinkedHashMap<>();
    private boolean remoteContext;
    private boolean found;

    private ComposeParser(Function<Path, Optional<String>> reader, String name) {
        this.reader = reader;
        this.name = name;
    }

    /**
     * @param files  the project's compose files in override order, absolute
     * @param reader a file's content, or empty when it cannot be read
     * @throws IllegalArgumentException when the project cannot give the service anything to run
     */
    public static Service service(List<Path> files, String name, Function<Path, Optional<String>> reader) {
        if (files.isEmpty() || name == null || name.isBlank()) {
            throw new IllegalArgumentException("devcontainer.json names no compose file or no service");
        }
        ComposeParser parser = new ComposeParser(reader, name);
        Path project = files.getFirst().getParent();
        reader.apply(project.resolve(".env")).ifPresent(parser::environment);
        files.forEach(file -> parser.file(file.normalize(), project));
        return parser.result(project);
    }

    /**
     * {@code devcontainerJson} with compose replaced by the service's image or build, for the devcontainer
     * CLI to build from a config in {@code configDirectory}.
     *
     * @param dockerfile the Dockerfile to build, when the service is built
     */
    public static String singleContainerConfig(String devcontainerJson, Service service, Path configDirectory,
                                               Path dockerfile) {
        ObjectNode config = (ObjectNode) JSON.readTree(devcontainerJson);
        config.remove(List.of("dockerComposeFile", "service", "runServices", "image", "build", "dockerFile",
            "context"));
        Build build = service.build();
        if (build == null) {
            config.put("image", service.image());
        } else {
            ObjectNode node = config.putObject("build");
            node.put("context", relative(configDirectory, build.context()));
            node.put("dockerfile", relative(configDirectory, dockerfile));
            if (build.target() != null) {
                node.put("target", build.target());
            }
            if (!build.args().isEmpty()) {
                build.args().forEach(node.putObject("args")::put);
            }
        }
        return JSON.writeValueAsString(config);
    }

    private static String relative(Path from, Path to) {
        String path = from.relativize(to).toString();
        return path.isEmpty() ? "." : path;
    }

    private Service result(Path project) {
        if (!found) {
            throw new IllegalArgumentException("the compose project has no service " + name);
        }
        Build build = null;
        if (builds && !remoteContext) {
            Path directory = context != null ? context : project;
            build = new Build(directory, directory.resolve(dockerfile != null ? dockerfile : "Dockerfile").normalize(),
                inline, target, args);
        }
        if (build == null && image == null) {
            throw new IllegalArgumentException("compose service " + name + " has neither image nor build"
                + (remoteContext ? " with a context in the repository" : ""));
        }
        List<String> ignored = new ArrayList<>();
        otherServices.forEach(other -> ignored.add("compose service " + other));
        ignoredKeys.forEach(key -> ignored.add("compose key " + key + " of service " + name));
        ignoredTopLevel.forEach(key -> ignored.add("compose top-level " + key));
        if (remoteContext) {
            ignored.add("compose key build of service " + name + " (its context is not a directory)");
        }
        return new Service(image, build, List.copyOf(ignored));
    }

    /** Merges one file, after what it includes, over what has been read. */
    private void file(Path file, Path project) {
        Map<?, ?> content = load(file);
        for (Object include : list(content.get("include"))) {
            Object paths = include instanceof Map<?, ?> map ? map.get("path") : include;
            Object directory = include instanceof Map<?, ?> map ? map.get("project_directory") : null;
            for (Object path : paths instanceof List<?> many ? many : List.of(String.valueOf(paths))) {
                Path included = file.resolveSibling(interpolate(String.valueOf(path))).normalize();
                file(included, directory == null ? included.getParent()
                    : file.resolveSibling(interpolate(directory.toString())).normalize());
            }
        }
        content.keySet().stream().map(String::valueOf)
            .filter(key -> !key.equals("services") && !key.equals("version") && !key.equals("name")
                && !key.equals("include") && !key.startsWith("x-"))
            .forEach(ignoredTopLevel::add);
        Map<?, ?> services = content.get("services") instanceof Map<?, ?> map ? map : Map.of();
        services.keySet().stream().map(String::valueOf).filter(other -> !other.equals(name))
            .forEach(otherServices::add);
        if (services.containsKey(name)) {
            found = true;
            service(file, project, services, name, new HashSet<>());
        }
    }

    /** Merges the service's definition, after the one it extends. */
    private void service(Path file, Path base, Map<?, ?> services, String service, Set<String> seen) {
        if (!seen.add(file + "#" + service)) {
            throw new IllegalArgumentException("compose service " + service + " extends itself");
        }
        if (!(services.get(service) instanceof Map<?, ?> definition)) {
            throw new IllegalArgumentException("compose file " + file + " has no service " + service);
        }
        Object extended = definition.get("extends");
        if (extended instanceof Map<?, ?> other && other.get("file") != null) {
            Path otherFile = file.resolveSibling(interpolate(other.get("file").toString())).normalize();
            Map<?, ?> content = load(otherFile);
            service(otherFile, otherFile.getParent(),
                content.get("services") instanceof Map<?, ?> map ? map : Map.of(),
                String.valueOf(other.get("service")), seen);
        } else if (extended != null) {
            service(file, base, services,
                String.valueOf(extended instanceof Map<?, ?> other ? other.get("service") : extended), seen);
        }
        definition.forEach((key, value) -> {
            switch (String.valueOf(key)) {
                case "extends" -> { }
                case "image" -> image = value == null ? image : interpolate(value.toString());
                case "build" -> build(value, base);
                default -> ignoredKeys.add(String.valueOf(key));
            }
        });
    }

    private void build(Object value, Path base) {
        if (value == null) {
            return;
        }
        builds = true;
        Map<?, ?> build = value instanceof Map<?, ?> map ? map : Map.of("context", value);
        if (build.get("context") != null) {
            String directory = interpolate(build.get("context").toString());
            remoteContext = directory.contains("://") || directory.startsWith("git@");
            context = remoteContext ? null : base.resolve(directory).normalize();
        }
        if (build.get("dockerfile") != null) {
            dockerfile = interpolate(build.get("dockerfile").toString());
        }
        if (build.get("dockerfile_inline") != null) {
            inline = interpolate(build.get("dockerfile_inline").toString());
        }
        if (build.get("target") != null) {
            target = interpolate(build.get("target").toString());
        }
        Object declared = build.get("args");
        if (declared instanceof Map<?, ?> map) {
            map.forEach((key, argument) -> argument(String.valueOf(key), argument));
        } else {
            for (Object assignment : list(declared)) {
                String text = String.valueOf(assignment);
                int equals = text.indexOf('=');
                argument(equals < 0 ? text : text.substring(0, equals), equals < 0 ? null : text.substring(equals + 1));
            }
        }
        build.keySet().stream().map(String::valueOf).filter(key -> !BUILD_KEYS.contains(key))
            .forEach(key -> ignoredKeys.add("build." + key));
    }

    /** An argument without a value takes the environment's, and is left out when that has none. */
    private void argument(String key, Object value) {
        String text = value == null ? variables.get(key) : interpolate(value.toString());
        if (text != null) {
            args.put(key, text);
        }
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private Map<?, ?> load(Path file) {
        String content = reader.apply(file)
            .orElseThrow(() -> new IllegalArgumentException("compose file " + file + " cannot be read"));
        Object loaded;
        try {
            loaded = new Yaml(new ComposeConstructor()).load(content);
        } catch (YAMLException e) {
            throw new IllegalArgumentException("compose file " + file + " cannot be read: " + e.getMessage(), e);
        }
        if (!(loaded instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("compose file " + file + " cannot be read: it is not a mapping");
        }
        return map;
    }

    private void environment(String dotEnv) {
        dotEnv.lines().map(String::strip).filter(line -> !line.startsWith("#") && line.indexOf('=') > 0)
            .forEach(line -> {
                int equals = line.indexOf('=');
                String key = line.substring(0, equals).replaceFirst("^export\\s+", "").strip();
                String value = line.substring(equals + 1).strip();
                if (value.length() > 1 && (value.startsWith("\"") && value.endsWith("\"")
                        || value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1);
                }
                variables.put(key, value);
            });
    }

    /** Compose's interpolation. A required variable that is unset reads as empty, like any other. */
    private String interpolate(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '$' || i + 1 == text.length()) {
                out.append(c);
            } else if (text.charAt(i + 1) == '$') {
                out.append('$');
                i++;
            } else if (text.charAt(i + 1) == '{') {
                int end = closingBrace(text, i + 2);
                if (end < 0) {
                    out.append(text.substring(i));
                    break;
                }
                out.append(expression(text.substring(i + 2, end)));
                i = end;
            } else {
                Matcher matcher = NAME.matcher(text).region(i + 1, text.length());
                if (matcher.lookingAt()) {
                    out.append(variables.getOrDefault(matcher.group(), ""));
                    i = matcher.end() - 1;
                } else {
                    out.append(c);
                }
            }
        }
        return out.toString();
    }

    /** What is between {@code ${}} and {@code }}: a name, then perhaps an operator and a word. */
    private String expression(String expression) {
        Matcher matcher = NAME.matcher(expression);
        if (!matcher.lookingAt()) {
            return "";
        }
        String value = variables.get(matcher.group());
        String rest = expression.substring(matcher.end());
        boolean emptyIsUnset = rest.startsWith(":");
        rest = emptyIsUnset ? rest.substring(1) : rest;
        boolean set = value != null && !(emptyIsUnset && value.isEmpty());
        if (rest.startsWith("-")) {
            return set ? value : interpolate(rest.substring(1));
        }
        if (rest.startsWith("+")) {
            return set ? interpolate(rest.substring(1)) : "";
        }
        return value != null ? value : "";
    }

    private static int closingBrace(String text, int from) {
        int depth = 1;
        for (int i = from; i < text.length(); i++) {
            if (text.charAt(i) == '{') {
                depth++;
            } else if (text.charAt(i) == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /** Also reads compose's {@code !reset} and {@code !override} merge tags. */
    private static final class ComposeConstructor extends SafeConstructor {

        ComposeConstructor() {
            super(new LoaderOptions());
            yamlConstructors.put(new Tag("!reset"), new AbstractConstruct() {
                @Override
                public Object construct(Node node) {
                    return null;
                }
            });
            yamlConstructors.put(new Tag("!override"), new AbstractConstruct() {
                @Override
                public Object construct(Node node) {
                    return switch (node) {
                        case ScalarNode scalar -> scalar.getValue();
                        case SequenceNode sequence -> constructSequence(sequence);
                        case MappingNode mapping -> constructMapping(mapping);
                        default -> null;
                    };
                }
            });
        }
    }
}
