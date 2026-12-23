package dev.orchard.vine;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/** Builds Kubernetes API clients. */
public final class KubernetesClients {

    private static final Path SERVICE_ACCOUNT = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");

    private KubernetesClients() {
    }

    /**
     * A client for {@code kubeconfig}; when null, for the in-cluster ServiceAccount, and outside a
     * cluster for the environment's kubeconfig.
     */
    public static KubernetesClient create(Path kubeconfig) {
        return create(kubeconfig, config -> { });
    }

    /** As {@link #create(Path)}, with {@code settings} applied to the configuration first. */
    public static KubernetesClient create(Path kubeconfig, Consumer<Config> settings) {
        Config config = kubeconfig != null
            ? Config.fromKubeconfig(kubeconfig.toFile())
            : inCluster(System.getenv(), SERVICE_ACCOUNT).orElseGet(() -> Config.autoConfigure(null));
        settings.accept(config);
        return new KubernetesClientBuilder().withConfig(config).build();
    }

    /** Built by hand because fabric8's autoconfiguration prefers a kubeconfig file to the ServiceAccount. */
    static Optional<Config> inCluster(Map<String, String> env, Path serviceAccount) {
        String host = env.get("KUBERNETES_SERVICE_HOST");
        String port = env.get("KUBERNETES_SERVICE_PORT");
        Path token = serviceAccount.resolve("token");
        if (host == null || port == null || !Files.isReadable(token)) {
            return Optional.empty();
        }
        String authority = (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
        return Optional.of(new ConfigBuilder(Config.empty())
            .withMasterUrl("https://" + authority)
            .withCaCertFile(serviceAccount.resolve("ca.crt").toString())
            .withOauthTokenProvider(() -> read(token))
            .build());
    }

    /** Read on every request: the kubelet rotates the token. */
    private static String read(Path token) {
        try {
            return Files.readString(token).trim();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
