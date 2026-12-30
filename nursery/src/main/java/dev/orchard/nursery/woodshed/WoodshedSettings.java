package dev.orchard.nursery.woodshed;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The deployment's Woodshed image cache. It is part of the platform, so it is set once on the server and
 * no provider instance configures it. A blank value is unset; a bad one fails startup.
 *
 * @param url                base URL of Woodshed as the groves' image pulls reach it; unset turns it off
 * @param registries         comma-separated registry hosts to pull through Woodshed; unset for the built-in list
 * @param buildkitConfigMap  ConfigMap in a grove's namespace holding a buildkitd config that mirrors the
 *                           registries through Woodshed; unset leaves plant pods without the mirror
 * @param buildkitConfigKey  key of that config in the ConfigMap; unset for {@value #DEFAULT_BUILDKIT_CONFIG_KEY}
 */
@ConfigurationProperties("orchard.woodshed")
public record WoodshedSettings(String url, String registries, String buildkitConfigMap, String buildkitConfigKey) {

    public static final String DEFAULT_BUILDKIT_CONFIG_KEY = "buildkitd.toml";
    private static final String DEFAULT_REGISTRIES = "docker.io,mcr.microsoft.com,ghcr.io";
    // A ConfigMap name is a DNS subdomain and a key is [-._a-zA-Z0-9]+; both become a volume and a path.
    private static final Pattern CONFIG_MAP = Pattern.compile("[a-z0-9]++(?:[-.][a-z0-9]++)*+");
    private static final Pattern CONFIG_KEY = Pattern.compile("[-._a-zA-Z0-9]++");

    // Both values end up in cloud-init YAML, shell arguments and path segments, so matching is strict:
    // no registry label may be empty, "..", or start with a hyphen.
    private static final String LABEL = "[a-z0-9]++(?:-++[a-z0-9]++)*+";
    private static final String PORT = "(?::(?<port>[0-9]{1,5}))?";
    private static final Pattern URL = Pattern.compile("https?://[A-Za-z0-9.\\-]+" + PORT + "/?");
    private static final Pattern REGISTRY = Pattern.compile(LABEL + "(?:\\." + LABEL + ")*+" + PORT);

    public WoodshedSettings {
        url = normalizeUrl("orchard.woodshed.url", url);
        registries = validateRegistries("orchard.woodshed.registries", registries);
        buildkitConfigMap = blankToNull(buildkitConfigMap);
        if (buildkitConfigMap != null && (buildkitConfigMap.length() > 253
                || !CONFIG_MAP.matcher(buildkitConfigMap).matches())) {
            throw new IllegalArgumentException(
                "orchard.woodshed.buildkit-config-map must be a lowercase ConfigMap name of at most 253 characters");
        }
        buildkitConfigKey = blankToNull(buildkitConfigKey);
        if (buildkitConfigKey != null && buildkitConfigMap == null) {
            throw new IllegalArgumentException("orchard.woodshed.buildkit-config-key needs "
                + "orchard.woodshed.buildkit-config-map");
        }
        if (buildkitConfigKey != null && (!CONFIG_KEY.matcher(buildkitConfigKey).matches()
                || buildkitConfigKey.length() > 253 || buildkitConfigKey.equals(".") || buildkitConfigKey.equals(".."))) {
            throw new IllegalArgumentException(
                "orchard.woodshed.buildkit-config-key must be a ConfigMap key: letters, digits, '-', '_', '.'");
        }
        if (buildkitConfigMap != null && buildkitConfigKey == null) {
            buildkitConfigKey = DEFAULT_BUILDKIT_CONFIG_KEY;
        }
    }

    public String registriesOrDefault() {
        return registries != null ? registries : DEFAULT_REGISTRIES;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String normalizeUrl(String name, String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        if (!matchesWithValidPort(URL, url)) {
            throw new IllegalArgumentException(name + " must be http(s)://host[:port] without a path, port 1-65535");
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String validateRegistries(String name, String registries) {
        if (registries == null || registries.isBlank()) {
            return null;
        }
        for (String registry : registries.split(",", -1)) {
            if (!matchesWithValidPort(REGISTRY, registry)) {
                throw new IllegalArgumentException(
                    name + " must be a comma-separated list of lowercase host[:port] without spaces, port 1-65535");
            }
        }
        return registries;
    }

    private static boolean matchesWithValidPort(Pattern pattern, String value) {
        Matcher matcher = pattern.matcher(value);
        if (!matcher.matches()) {
            return false;
        }
        String port = matcher.group("port");
        if (port == null) {
            return true;
        }
        int number = Integer.parseInt(port);
        return number >= 1 && number <= 65535;
    }
}
