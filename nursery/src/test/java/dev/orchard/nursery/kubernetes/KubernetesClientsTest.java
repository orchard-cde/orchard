package dev.orchard.nursery.kubernetes;

import io.fabric8.kubernetes.client.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KubernetesClientsTest {

    private static final Map<String, String> IN_POD =
        Map.of("KUBERNETES_SERVICE_HOST", "10.0.0.1", "KUBERNETES_SERVICE_PORT", "443");

    @TempDir
    Path account;

    private void mountAccount() throws IOException {
        Files.writeString(account.resolve("token"), "first\n");
        Files.writeString(account.resolve("ca.crt"), "ca");
    }

    @Test
    void inClusterUsesTheServiceAccountAndRereadsItsToken() throws IOException {
        mountAccount();

        Config config = KubernetesClients.inCluster(IN_POD, account).orElseThrow();

        assertThat(config.getMasterUrl()).startsWith("https://10.0.0.1:443");
        assertThat(config.getRequestTimeout()).isEqualTo(Config.DEFAULT_REQUEST_TIMEOUT);
        assertThat(config.getCaCertFile()).isEqualTo(account.resolve("ca.crt").toString());
        assertThat(config.getOauthTokenProvider().getToken()).isEqualTo("first");
        Files.writeString(account.resolve("token"), "rotated");
        assertThat(config.getOauthTokenProvider().getToken()).isEqualTo("rotated");
    }

    @Test
    void bracketsAnIpv6ServiceHost() throws IOException {
        mountAccount();

        Config config = KubernetesClients.inCluster(
            Map.of("KUBERNETES_SERVICE_HOST", "fd00::1", "KUBERNETES_SERVICE_PORT", "443"), account).orElseThrow();

        assertThat(config.getMasterUrl()).startsWith("https://[fd00::1]:443");
    }

    @Test
    void notInAClusterWithoutATokenOrServiceHost() throws IOException {
        assertThat(KubernetesClients.inCluster(IN_POD, account)).isEmpty();
        mountAccount();
        assertThat(KubernetesClients.inCluster(Map.of(), account)).isEmpty();
    }
}
