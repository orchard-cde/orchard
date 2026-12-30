package dev.orchard.nursery.woodshed;

import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Cloud-init fragments that point a VM's Docker at the Woodshed image cache. Both arguments must
 * already be validated by {@link WoodshedSettings}: they are placed into YAML, TOML and shell unescaped.
 */
public final class WoodshedCloudInit {

    private static final String CERTS_DIR = "/etc/docker/certs.d/";

    private WoodshedCloudInit() {}

    /** A {@code write_files:} block, or {@code ""} when {@code url} is null. */
    public static String writeFiles(String url, String registries) {
        if (url == null) {
            return "";
        }
        return "write_files:\n"
            + file("/etc/docker/daemon.json", "{\"features\":{\"containerd-snapshotter\":true}}\n")
            + hosts(registries)
                .map(registry -> file(hostsToml(registry), """
                    server = "https://%s"

                    [host."%s"]
                      capabilities = ["pull", "resolve"]
                    """.formatted(registry.equals("docker.io") ? "registry-1.docker.io" : registry, url)))
                .collect(Collectors.joining());
    }

    /**
     * A {@code runcmd} item that drops the mirror configuration when Woodshed does not answer, since
     * Docker does not give up on a hung mirror by itself. It always exits 0. {@code ""} when
     * {@code url} is null.
     */
    public static String bootCheck(String url, String registries) {
        if (url == null) {
            return "";
        }
        String files = hosts(registries)
            .map(registry -> "'" + hostsToml(registry) + "'")
            .collect(Collectors.joining(" "));
        return "  - \"curl -fsS --max-time 5 -o /dev/null '" + url + "/v2/' || rm -f " + files + " || true\"\n";
    }

    private static Stream<String> hosts(String registries) {
        return Arrays.stream(registries.split(",")).distinct();
    }

    private static String hostsToml(String registry) {
        return CERTS_DIR + registry + "/hosts.toml";
    }

    private static String file(String path, String content) {
        return "  - path: \"" + path + "\"\n"
            + "    content: |\n"
            + content.indent(6);
    }
}
