package dev.orchard.nursery.woodshed;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The values that point a grove provider at the Woodshed image cache. */
public final class Woodshed {

    private static final String DEFAULT_REGISTRIES = "docker.io,mcr.microsoft.com,ghcr.io";

    // Both values end up in cloud-init YAML, TOML, shell arguments and path segments, so matching is
    // strict: no registry label may be empty, "..", or start with a hyphen.
    private static final String LABEL = "[a-z0-9]++(?:-++[a-z0-9]++)*+";
    private static final String PORT = "(?::(?<port>[0-9]{1,5}))?";
    private static final Pattern URL = Pattern.compile("https?://[A-Za-z0-9.\\-]+" + PORT + "/?");
    private static final Pattern REGISTRY = Pattern.compile(LABEL + "(?:\\." + LABEL + ")*+" + PORT);

    private Woodshed() {}

    /**
     * The base URL without a trailing slash, or null when {@code url} is null or blank.
     *
     * @param name what the error message calls the value
     */
    public static String normalizeUrl(String name, String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        if (!matchesWithValidPort(URL, url)) {
            throw new IllegalArgumentException(name + " must be http(s)://host[:port] without a path, port 1-65535");
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /**
     * {@code registries} unchanged; null is unset.
     *
     * @param name what the error message calls the value
     */
    public static String validateRegistries(String name, String registries) {
        if (registries == null) {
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

    public static String registriesOrDefault(String registries) {
        return registries != null ? registries : DEFAULT_REGISTRIES;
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
