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
import java.util.Collection;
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
import java.util.stream.Collectors;

/**
 * Reads what one service of a compose project is built from, without a compose engine: its
 * {@code image} or {@code build}, over several files, {@code include} and {@code extends}. Everything else
 * of the project is named in {@link Service#ignored()}, as is any path outside the workspace. There is no
 * host environment: variables come from the {@code .env} file beside the first compose file.
 *
 * <p>The files are a repository's, so what they can make this process do is bounded: the number of files,
 * the chains of them, the length of what interpolation produces and its nesting.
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

    private static final int MAX_FILES = 50;
    private static final int MAX_DEPTH = 20;
    private static final int MAX_LENGTH = 1 << 20;
    /** How many ignored things of a kind are named, and how much of each name. */
    private static final int MAX_NAMED = 20;
    private static final int MAX_SHOWN = 100;

    private final Function<Path, Optional<String>> reader;
    private final String name;
    private final Path root;
    private final Set<Path> included = new HashSet<>();
    private final Set<String> ignoredPaths = new LinkedHashSet<>();
    /** Files read, and characters interpolation has produced. */
    private int loaded;
    private int length;
    private final Map<String, String> variables = new LinkedHashMap<>();
    private final Set<String> otherServices = new LinkedHashSet<>();
    private final Set<String> ignoredKeys = new LinkedHashSet<>();
    private final Set<String> ignoredTopLevel = new LinkedHashSet<>();

    /** The service's settings as merged so far. */
    private String image;
    private boolean builds;
    private Path context;
    private String dockerfile;
    private String inline;
    private String target;
    private final Map<String, String> args = new LinkedHashMap<>();
    private boolean remoteContext;
    private boolean found;

    private ComposeParser(Function<Path, Optional<String>> reader, String name, Path root) {
        this.reader = reader;
        this.name = name;
        this.root = root;
    }

    /**
     * @param files  the project's compose files in override order, absolute
     * @param root   the workspace; a path outside it, as written, is neither read nor built. Links are for
     *               {@code reader} to refuse, and nothing here follows those of a build's paths
     * @param reader a file's content, or empty when it cannot be read
     * @throws IllegalArgumentException when the project cannot give the service anything to run
     */
    public static Service service(List<Path> files, String name, Path root, Function<Path, Optional<String>> reader) {
        if (files.isEmpty() || name == null || name.isBlank()) {
            throw new IllegalArgumentException("devcontainer.json names no compose file or no service");
        }
        ComposeParser parser = new ComposeParser(reader, name, root);
        Path project = files.getFirst().normalize().getParent();
        if (project.startsWith(root)) {
            reader.apply(project.resolve(".env")).ifPresent(parser::environment);
        }
        files.stream().map(Path::normalize).filter(file -> parser.inside(file, "file")).forEach(file -> {
            parser.included.add(file);
            parser.file(file, project, 0);
        });
        return parser.result(project.startsWith(root) ? project : root);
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
            throw new IllegalArgumentException("the compose project has no service " + shown(name));
        }
        Build build = null;
        if (builds && !remoteContext) {
            Path directory = context != null ? context : project;
            Path file = directory.resolve(dockerfile != null ? dockerfile : "Dockerfile").normalize();
            build = new Build(directory, inside(file, "dockerfile") ? file : directory.resolve("Dockerfile"),
                inline, target, args);
        }
        if (build == null && image == null) {
            throw new IllegalArgumentException("compose service " + shown(name) + " has neither image nor build"
                + (remoteContext ? " with a context in the repository" : ""));
        }
        List<String> ignored = new ArrayList<>();
        otherServices.stream().limit(MAX_NAMED).forEach(other -> ignored.add("compose service " + shown(other)));
        more(ignored, otherServices, "compose services");
        if (!ignoredKeys.isEmpty()) {
            ignored.add("compose keys of service " + shown(name) + ": " + listed(ignoredKeys));
        }
        if (!ignoredTopLevel.isEmpty()) {
            ignored.add("compose top-level keys: " + listed(ignoredTopLevel));
        }
        ignoredPaths.stream().limit(MAX_NAMED).forEach(ignored::add);
        more(ignored, ignoredPaths, "compose paths outside the workspace");
        if (remoteContext) {
            ignored.add("compose key build of service " + shown(name) + " (its context is not a directory)");
        }
        return new Service(image, build, List.copyOf(ignored));
    }

    /** A name or path for a message, cut short: it can be as long as its file. */
    private static String shown(String text) {
        return text.length() <= MAX_SHOWN ? text : text.substring(0, MAX_SHOWN) + "...";
    }

    private static String listed(Set<String> names) {
        String first = names.stream().limit(MAX_NAMED).map(ComposeParser::shown).collect(Collectors.joining(", "));
        return names.size() <= MAX_NAMED ? first : first + " (and " + (names.size() - MAX_NAMED) + " more)";
    }

    private static void more(List<String> ignored, Set<String> names, String what) {
        if (names.size() > MAX_NAMED) {
            ignored.add((names.size() - MAX_NAMED) + " more " + what);
        }
    }

    /** Merges one file, after what it includes, over what has been read. */
    private void file(Path file, Path project, int depth) {
        requireShallow(depth);
        Map<?, ?> content = load(file);
        for (Object include : list(content.get("include"))) {
            Map<?, ?> longForm = include instanceof Map<?, ?> map ? map : null;
            Object paths = longForm != null ? longForm.get("path") : include;
            Object declared = longForm != null ? longForm.get("project_directory") : null;
            Path directory = declared == null ? null : file.resolveSibling(interpolate(text(declared))).normalize();
            // Only the long form takes a list.
            for (Object path : longForm != null && paths instanceof List<?> many ? many : List.of(text(paths))) {
                Path other = file.resolveSibling(interpolate(text(path))).normalize();
                // Once is enough, and so a file that includes itself ends there.
                if (inside(other, "file") && included.add(other)) {
                    file(other, directory != null && directory.startsWith(root) ? directory : other.getParent(),
                        depth + 1);
                }
            }
        }
        content.keySet().stream().map(ComposeParser::text)
            .filter(key -> !key.equals("services") && !key.equals("version") && !key.equals("name")
                && !key.equals("include") && !key.startsWith("x-"))
            .forEach(ignoredTopLevel::add);
        Map<?, ?> services = content.get("services") instanceof Map<?, ?> map ? map : Map.of();
        services.keySet().stream().map(ComposeParser::text).filter(other -> !other.equals(name))
            .forEach(otherServices::add);
        if (services.containsKey(name)) {
            found = true;
            service(file, project, services, name, new HashSet<>());
        }
    }

    /** Merges the service's definition, after the one it extends. */
    private void service(Path file, Path base, Map<?, ?> services, String service, Set<String> seen) {
        if (!seen.add(file + "#" + service)) {
            throw new IllegalArgumentException("compose service " + shown(service) + " extends itself");
        }
        requireShallow(seen.size() - 1);
        if (!(services.get(service) instanceof Map<?, ?> definition)) {
            throw new IllegalArgumentException("compose file " + file + " has no service " + shown(service));
        }
        Object extended = definition.get("extends");
        if (extended instanceof Map<?, ?> other && other.get("file") != null) {
            Path otherFile = file.resolveSibling(interpolate(text(other.get("file")))).normalize();
            if (inside(otherFile, "file")) {
                Map<?, ?> content = load(otherFile);
                service(otherFile, otherFile.getParent(),
                    content.get("services") instanceof Map<?, ?> map ? map : Map.of(),
                    text(other.get("service")), seen);
            }
        } else if (extended != null) {
            service(file, base, services,
                text(extended instanceof Map<?, ?> other ? other.get("service") : extended), seen);
        }
        definition.forEach((key, value) -> {
            switch (text(key)) {
                case "extends" -> { }
                case "image" -> image = value == null ? image : interpolate(text(value));
                case "build" -> build(value, base);
                default -> ignoredKeys.add(text(key));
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
            String directory = interpolate(text(build.get("context")));
            remoteContext = directory.contains("://") || directory.startsWith("git@");
            Path resolved = remoteContext ? null : base.resolve(directory).normalize();
            context = resolved != null && inside(resolved, "build context") ? resolved : null;
        }
        if (build.get("dockerfile") != null) {
            dockerfile = interpolate(text(build.get("dockerfile")));
        }
        if (build.get("dockerfile_inline") != null) {
            inline = interpolate(text(build.get("dockerfile_inline")));
        }
        if (build.get("target") != null) {
            target = interpolate(text(build.get("target")));
        }
        Object declared = build.get("args");
        if (declared instanceof Map<?, ?> map) {
            map.forEach((key, argument) -> argument(text(key), argument));
        } else {
            for (Object assignment : list(declared)) {
                String text = text(assignment);
                int equals = text.indexOf('=');
                argument(equals < 0 ? text : text.substring(0, equals), equals < 0 ? null : text.substring(equals + 1));
            }
        }
        build.keySet().stream().map(ComposeParser::text).filter(key -> !BUILD_KEYS.contains(key))
            .forEach(key -> ignoredKeys.add("build." + key));
    }

    /** An argument without a value takes the environment's, and is left out when that has none. */
    private void argument(String key, Object value) {
        String text = value == null ? variables.get(key) : interpolate(text(value));
        if (text != null) {
            args.put(key, text);
        }
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    /** Whether {@code path} is in the workspace; one that is not is named as ignored. */
    private boolean inside(Path path, String kind) {
        if (path.startsWith(root)) {
            return true;
        }
        ignoredPaths.add("compose " + kind + " " + shown(path.toString()) + " (outside the workspace)");
        return false;
    }

    /** A YAML scalar as text. A collection's text can be far larger than the file, through aliases. */
    private static String text(Object value) {
        if (value instanceof Collection<?> || value instanceof Map<?, ?>) {
            throw new IllegalArgumentException("a compose value that must be a single value is a collection");
        }
        return String.valueOf(value);
    }

    private static void requireShallow(int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("the compose project chains too many files or services");
        }
    }

    private Map<?, ?> load(Path file) {
        if (++loaded > MAX_FILES) {
            throw new IllegalArgumentException("the compose project reads too many files");
        }
        String content = reader.apply(file)
            .orElseThrow(() -> new IllegalArgumentException("compose file " + file + " cannot be read"));
        Object document;
        try {
            document = new Yaml(new ComposeConstructor()).load(content);
        } catch (YAMLException e) {
            throw new IllegalArgumentException("compose file " + file + " cannot be read: " + e.getMessage(), e);
        }
        if (!(document instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("compose file " + file + " cannot be read: it is not a mapping");
        }
        return map;
    }

    private void environment(String dotEnv) {
        dotEnv.lines().map(String::strip).filter(line -> !line.startsWith("#") && line.indexOf('=') > 0)
            .forEach(line -> {
                int equals = line.indexOf('=');
                String key = line.substring(0, equals).replaceFirst("^export\\s+", "").strip();
                variables.put(key, value(line.substring(equals + 1)));
            });
    }

    /**
     * As compose reads what follows the {@code =}: what is between quotes, or else what comes before a
     * {@code #} that follows a space.
     */
    private static String value(String written) {
        String value = written.strip();
        if (value.startsWith("\"") || value.startsWith("'")) {
            int closing = value.indexOf(value.charAt(0), 1);
            if (closing > 0) {
                return value.substring(1, closing);
            }
        }
        return written.replaceFirst("\\s#.*", "").strip();
    }

    /** Compose's interpolation. A required variable that is unset reads as empty, like any other. */
    private String interpolate(String text) {
        return interpolate(text, 0);
    }

    private String interpolate(String text, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("a compose value's variables are nested too deeply");
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            requireShort(length + out.length());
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
                out.append(expression(text.substring(i + 2, end), depth));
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
        length += out.length();
        requireShort(length);
        return out.toString();
    }

    private static void requireShort(int length) {
        if (length > MAX_LENGTH) {
            throw new IllegalArgumentException("the compose project's interpolated values are too long");
        }
    }

    /** What is between {@code ${}} and {@code }}: a name, then perhaps an operator and a word. */
    private String expression(String expression, int depth) {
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
            return set ? value : interpolate(rest.substring(1), depth + 1);
        }
        if (rest.startsWith("+")) {
            return set ? interpolate(rest.substring(1), depth + 1) : "";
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
