package dev.orchard.vine;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.JSON;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaim;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.util.ClientBuilder;
import io.kubernetes.client.util.KubeConfig;
import io.kubernetes.client.util.credentials.TokenFileAuthentication;
import okhttp3.OkHttpClient;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.Arrays;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Builds Kubernetes API clients. */
public final class KubernetesClients {

    private static final Path SERVICE_ACCOUNT = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration PING_INTERVAL = Duration.ofSeconds(30);
    /** How long a token from a kubeconfig, an exec plugin's included, is used before it is asked for again. */
    private static final Duration TOKEN_REFRESH = Duration.ofMinutes(1);

    static {
        configureJson();
    }

    private KubernetesClients() {
    }

    /**
     * A client for {@code kubeconfig}; when null, for the in-cluster ServiceAccount, and outside a
     * cluster for the environment's kubeconfig.
     */
    public static ApiClient create(Path kubeconfig) {
        return create(kubeconfig, PING_INTERVAL);
    }

    /** As {@link #create(Path)}, pinging WebSockets every {@code pingInterval}, or never when it is zero. */
    public static ApiClient create(Path kubeconfig, Duration pingInterval) {
        return create(kubeconfig, pingInterval, System.getenv());
    }

    private static ApiClient create(Path kubeconfig, Duration pingInterval, Map<String, String> env) {
        try {
            Settings settings;
            // The environment's proxy goes with the environment's kubeconfig, not with a named one
            Map<String, String> proxyEnv = Map.of();
            if (kubeconfig != null) {
                settings = fromKubeconfig(kubeconfig);
            } else {
                Optional<ClientBuilder> inCluster = inCluster(env, SERVICE_ACCOUNT);
                if (inCluster.isPresent()) {
                    settings = new Settings(inCluster.get(), null);
                } else {
                    settings = fromEnvironment(env);
                    proxyEnv = env;
                }
            }
            ApiClient client = settings.builder().setPingInterval(pingInterval).setReadTimeout(REQUEST_TIMEOUT).build();
            OkHttpClient http = ApiProxy.apply(client.getHttpClient(), URI.create(client.getBasePath()),
                settings.proxyUrl(), proxyEnv);
            // Every exec holds its request open, and the transport's defaults allow five to one host
            http.dispatcher().setMaxRequests(Integer.MAX_VALUE);
            http.dispatcher().setMaxRequestsPerHost(Integer.MAX_VALUE);
            return client.setHttpClient(http.newBuilder().addInterceptor(new RetryInterceptor()).build());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot configure the Kubernetes client", e);
        }
    }

    /** What a kubeconfig or the ServiceAccount says about reaching the API server. */
    private record Settings(ClientBuilder builder, String proxyUrl) {
    }

    /** Releases the client's threads and idle connections; {@link ApiClient} has no close of its own. */
    public static void close(ApiClient client) {
        client.getHttpClient().dispatcher().executorService().shutdown();
        client.getHttpClient().connectionPool().evictAll();
    }

    /** Built here because the client's own discovery prefers a kubeconfig file to the ServiceAccount. */
    private static Optional<ClientBuilder> inCluster(Map<String, String> env, Path serviceAccount) throws IOException {
        String host = env.get("KUBERNETES_SERVICE_HOST");
        String port = env.get("KUBERNETES_SERVICE_PORT");
        Path token = serviceAccount.resolve("token");
        if (host == null || port == null || !Files.isReadable(token)) {
            return Optional.empty();
        }
        String authority = (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
        return Optional.of(new ClientBuilder()
            .setBasePath("https://" + authority)
            .setCertificateAuthority(Files.readAllBytes(serviceAccount.resolve("ca.crt")))
            // Zero: read on every request, as the kubelet rotates the token.
            .setAuthentication(new TokenFileAuthentication(token.toString(), Duration.ZERO)));
    }

    /**
     * The first file {@code KUBECONFIG} lists that exists, else {@code ~/.kube/config}, else an
     * unauthenticated default.
     */
    private static Settings fromEnvironment(Map<String, String> env) throws IOException {
        Optional<Path> listed = Arrays.stream(env.getOrDefault("KUBECONFIG", "").split(File.pathSeparator))
            .filter(entry -> !entry.isEmpty())
            .map(Path::of)
            .filter(Files::isRegularFile)
            .findFirst();
        if (listed.isPresent()) {
            return fromKubeconfig(listed.get());
        }
        Path home = Path.of(System.getProperty("user.home"), ".kube", "config");
        return Files.isRegularFile(home) ? fromKubeconfig(home) : new Settings(new ClientBuilder(), null);
    }

    private static Settings fromKubeconfig(Path file) throws IOException {
        try (Reader reader = Files.newBufferedReader(file)) {
            KubeConfig config = KubeConfig.loadKubeConfig(reader);
            // relative paths in the file are relative to it
            config.setFile(file.toFile());
            return new Settings(ClientBuilder.kubeconfig(config, TOKEN_REFRESH), ApiProxy.of(config));
        }
    }

    /**
     * Two faults of the client's {@link JSON}, mended for the whole JVM. Its models refuse a response
     * with a field they do not know, so a cluster newer than the client would fail every read; this is
     * {@code JSON} set up as it sets itself up, less the per-model validators, which skips such fields.
     * And a model writes every list and map it was never given as an empty one, those the cluster has
     * not heard of included; they are left out of the pods and volume claims this code creates.
     */
    private static void configureJson() {
        // runs JSON's static setup now, so that it cannot later overwrite the replacement
        new JSON();
        DateTimeFormatter microTime = new DateTimeFormatterBuilder()
            .parseDefaulting(ChronoField.OFFSET_SECONDS, 0)
            .append(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 6, 6, true)
            .optionalEnd()
            .appendLiteral("Z")
            .toFormatter();
        GsonBuilder gson = JSON.createGson()
            .registerTypeAdapter(Date.class, new JSON.DateTypeAdapter())
            .registerTypeAdapter(java.sql.Date.class, new JSON.SqlDateTypeAdapter())
            .registerTypeAdapter(OffsetDateTime.class, new JSON.OffsetDateTimeTypeAdapter(microTime))
            .registerTypeAdapter(LocalDate.class, new JSON.LocalDateTypeAdapter())
            .registerTypeAdapter(byte[].class, new JSON.ByteArrayAdapter())
            .registerTypeAdapterFactory(new WithoutEmpties(Set.of(V1Pod.class, V1PersistentVolumeClaim.class)));
        JSON.setGson(gson.create());
    }

    /** Writes objects of {@code types} without their empty lists and maps. */
    private record WithoutEmpties(Set<Class<?>> types) implements TypeAdapterFactory {

        @Override
        public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            if (!types.contains(type.getRawType())) {
                return null;
            }
            TypeAdapter<T> delegate = gson.getDelegateAdapter(this, type);
            TypeAdapter<JsonElement> elements = gson.getAdapter(JsonElement.class);
            return new TypeAdapter<T>() {
                @Override
                public void write(JsonWriter out, T value) throws IOException {
                    JsonElement tree = delegate.toJsonTree(value);
                    prune(tree);
                    elements.write(out, tree);
                }

                @Override
                public T read(JsonReader in) throws IOException {
                    return delegate.read(in);
                }
            };
        }

        private static void prune(JsonElement element) {
            if (element.isJsonArray()) {
                element.getAsJsonArray().forEach(WithoutEmpties::prune);
            } else if (element.isJsonObject()) {
                JsonObject object = element.getAsJsonObject();
                object.entrySet().forEach(member -> prune(member.getValue()));
                object.entrySet().removeIf(member ->
                    member.getValue().isJsonArray() && member.getValue().getAsJsonArray().isEmpty()
                    || member.getValue().isJsonObject() && member.getValue().getAsJsonObject().isEmpty());
            }
        }
    }
}
