package dev.orchard.nursery.kubernetes;

import io.kubernetes.client.openapi.models.V1Container;
import io.kubernetes.client.openapi.models.V1EnvVar;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** Points the plant pod's BuildKit at the Woodshed image cache, as a registry mirror. */
final class WoodshedBuildKit {

    /**
     * Starts BuildKit as the image's entrypoint does, with the mirror only if Woodshed answers within 5 s:
     * BuildKit does not give up on a mirror that never answers. Kubernetes would expand {@code $(name)}
     * here, so there is none.
     */
    private static final String START = """
        if timeout 5 wget -q -O /dev/null "$WOODSHED_URL/v2/"; then
            printf %s "$BUILDKITD_TOML" >/tmp/buildkitd.toml
            set -- "$@" --config /tmp/buildkitd.toml
        else
            echo "Woodshed did not answer at $WOODSHED_URL; building without it" >&2
        fi
        exec rootlesskit buildkitd "$@"
        """;

    private WoodshedBuildKit() {}

    /** Both values are already validated: they are placed into TOML unescaped. */
    static void mirror(V1Container buildkitd, String url, String registries) {
        buildkitd
            .command(List.of("sh", "-c", START, "sh"))
            .env(List.of(
                new V1EnvVar().name("WOODSHED_URL").value(url),
                new V1EnvVar().name("BUILDKITD_TOML").value(toml(URI.create(url), registries))));
    }

    private static String toml(URI url, String registries) {
        String mirror = url.getRawAuthority();
        String toml = Arrays.stream(registries.split(","))
            .distinct()
            // The mirror has its own table, and a table given twice stops buildkitd.
            .filter(registry -> !registry.equals(mirror))
            .map(registry -> "[registry.\"" + registry + "\"]\n  mirrors = [\"" + mirror + "\"]\n")
            .collect(Collectors.joining());
        return url.getScheme().equals("http") ? toml + "[registry.\"" + mirror + "\"]\n  http = true\n" : toml;
    }
}
