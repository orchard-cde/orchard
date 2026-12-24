package dev.orchard.vine;

import io.kubernetes.client.util.KubeConfig;
import okhttp3.Credentials;
import okhttp3.OkHttpClient;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The proxy a kubeconfig or the environment names for an API server, which the client does not read.
 * With neither, the JVM's own {@code https.proxyHost} settings apply.
 */
final class ApiProxy {

    private static final Pattern ADDRESS = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}|[0-9a-fA-F]*:[0-9a-fA-F:.]*");

    private ApiProxy() {
    }

    /** The {@code proxy-url} of the current context's cluster, or null. */
    static String of(KubeConfig config) {
        Object context = named(config.getContexts(), config.getCurrentContext(), "context");
        Object cluster = context instanceof Map<?, ?> map
            ? named(config.getClusters(), (String) map.get("cluster"), "cluster") : null;
        return cluster instanceof Map<?, ?> map ? (String) map.get("proxy-url") : null;
    }

    private static Object named(List<Object> entries, String name, String key) {
        for (Object entry : entries) {
            if (entry instanceof Map<?, ?> map && map.get("name").equals(name)) {
                return map.get(key);
            }
        }
        return null;
    }

    /**
     * Routes {@code client} to {@code server} through {@code proxyUrl}, else through what {@code env}
     * names for the server's scheme. A host that {@code NO_PROXY} covers is reached directly.
     */
    static OkHttpClient apply(OkHttpClient client, URI server, String proxyUrl, Map<String, String> env) {
        String named = proxyUrl != null ? proxyUrl
            : env.getOrDefault("http".equals(server.getScheme()) ? "HTTP_PROXY" : "HTTPS_PROXY", env.get("ALL_PROXY"));
        if (named == null || named.isBlank()) {
            return client;
        }
        if (bypassed(server.getHost(), env.get("NO_PROXY"))) {
            return client.newBuilder().proxy(Proxy.NO_PROXY).build();
        }
        URI proxy = URI.create(named.contains("://") ? named : server.getScheme() + "://" + named);
        if (proxy.getHost() == null || proxy.getPort() < 0) {
            throw new IllegalArgumentException("A proxy URL needs a host and a port");
        }
        Proxy.Type type = proxy.getScheme().startsWith("socks") ? Proxy.Type.SOCKS : Proxy.Type.HTTP;
        OkHttpClient.Builder builder = client.newBuilder()
            .proxy(new Proxy(type, InetSocketAddress.createUnresolved(proxy.getHost(), proxy.getPort())));
        String userInfo = proxy.getUserInfo();
        if (userInfo != null) {
            String[] user = userInfo.split(":", 2);
            String credentials = Credentials.basic(user[0], user.length > 1 ? user[1] : "");
            builder.proxyAuthenticator((route, response) ->
                response.request().header("Proxy-Authorization") != null ? null
                    : response.request().newBuilder().header("Proxy-Authorization", credentials).build());
        }
        return builder.build();
    }

    /** Entries are host suffixes, addresses or address blocks, separated by commas. */
    private static boolean bypassed(String host, String noProxy) {
        if (noProxy == null) {
            return false;
        }
        String bare = host.replace("[", "").replace("]", "");
        return Arrays.stream(noProxy.split(",")).map(String::strip).filter(entry -> !entry.isEmpty())
            .anyMatch(entry -> entry.equals("*") || bare.endsWith(entry) || inBlock(bare, entry));
    }

    private static boolean inBlock(String host, String block) {
        String[] parts = block.split("/", 2);
        if (parts.length != 2 || !ADDRESS.matcher(host).matches() || !ADDRESS.matcher(parts[0]).matches()) {
            return false;
        }
        try {
            // both are literal addresses, so neither is looked up
            byte[] address = InetAddress.getByName(host).getAddress();
            byte[] network = InetAddress.getByName(parts[0]).getAddress();
            int bits = Integer.parseInt(parts[1]);
            if (address.length != network.length || bits < 0 || bits > address.length * 8) {
                return false;
            }
            for (int i = 0; i < bits; i++) {
                if (((address[i / 8] ^ network[i / 8]) & (0x80 >> (i % 8))) != 0) {
                    return false;
                }
            }
            return true;
        } catch (UnknownHostException | NumberFormatException e) {
            return false;
        }
    }
}
