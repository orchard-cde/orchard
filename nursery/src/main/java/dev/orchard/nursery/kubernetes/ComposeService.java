package dev.orchard.nursery.kubernetes;

import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * What a pod grove takes of one service in {@code docker compose config --format json}: its {@code image}
 * and {@code build}, as compose resolved them. Compose writes each {@code $} of a value as {@code $$}, so
 * that its output can be read as a project again; the records here hold the values themselves.
 */
record ComposeService(String image, Build build) {

    /** @param context absolute, unless it is a URL; {@code dockerfile} is relative to it, or absolute */
    record Build(String context, String dockerfile, @JsonProperty("dockerfile_inline") String dockerfileInline,
                 Map<String, String> args, String target) {

        Build {
            context = literal(context);
            dockerfile = literal(dockerfile);
            dockerfileInline = literal(dockerfileInline);
            target = literal(target);
            Map<String, String> written = new LinkedHashMap<>();
            if (args != null) {
                args.forEach((name, value) -> {
                    // An argument nothing gives a value has none to pass on.
                    if (value != null) {
                        written.put(name, literal(value));
                    }
                });
            }
            args = written;
        }

        /** Whether what is built, as written, is in {@code root}: links are not followed. */
        boolean isWithin(Path root) {
            if (context == null || context.contains("://") || context.startsWith("git@")) {
                return false;
            }
            Path directory = Path.of(context).normalize();
            return directory.startsWith(root)
                && (dockerfileInline != null || dockerfile(directory).startsWith(root));
        }

        Path dockerfile(Path directory) {
            return directory.resolve(dockerfile == null ? "Dockerfile" : dockerfile).normalize();
        }
    }

    ComposeService {
        image = literal(image);
    }

    private record Project(Map<String, ComposeService> services) {
    }

    static Optional<ComposeService> read(String config, String name) {
        Map<String, ComposeService> services = JsonMapper.shared().readValue(config, Project.class).services();
        return Optional.ofNullable(services == null ? null : services.get(name));
    }

    private static String literal(String value) {
        return value == null ? null : value.replace("$$", "$");
    }
}
