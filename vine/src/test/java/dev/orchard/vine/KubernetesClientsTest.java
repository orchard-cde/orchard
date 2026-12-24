package dev.orchard.vine;

import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.apis.CoreV1Api;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.util.ClientBuilder;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

    /** A self-signed CA, only ever parsed. */
    private static final String CA = """
        -----BEGIN CERTIFICATE-----
        MIIC5jCCAc6gAwIBAgIUdp56smfpi6+1Alh3MNhkT0Cz8kAwDQYJKoZIhvcNAQEL
        BQAwEjEQMA4GA1UEAwwHdGVzdC1jYTAgFw0yNjEyMjQwNTIyMjNaGA8yMTI2MTEz
        MDA1MjIyM1owEjEQMA4GA1UEAwwHdGVzdC1jYTCCASIwDQYJKoZIhvcNAQEBBQAD
        ggEPADCCAQoCggEBAK29x58l4bTYzvTqYt2DmVGobMwuuXO6ZJhivHNg21AMcfGm
        RmZNdwCAZz2aJCCjQDnztMSCy5GQ3MlYW8bX8OhcXQlrsmXRSXgFIUsf8/2lVupL
        pLeERwLAqeWARymGqelRqmmXHUKKGcaoZ3W2gFMtusMRD/o9WqgnGs6i1sCU5axk
        X4HeDDyesvOToC9jFYK57H7Vgh8RIjjo+x7sI7LOjSsUripg2fGpVeoCTpgJae4W
        QqlyWxayElwa8Djy1kpiS5ImkomNMfvbqXiFUgOtbYFMLpfr8bk0ZE70/IUTTG6s
        ijS0UHHqbDWn0wUqLpr6tFY01dPojXBzMcDjwR0CAwEAAaMyMDAwHQYDVR0OBBYE
        FM6N4ecmBZjzrUXOsBYlUFWn7n8UMA8GA1UdEwEB/wQFMAMBAf8wDQYJKoZIhvcN
        AQELBQADggEBAASaWDnrGVSBXFldwhSGF6hB7pmxadd/hOubPLPKpoYHcDNLgjPR
        oq9CNlEy5UHaN2JkasvKvIRWhh/3orgCy4jSQ1VIwzXiWfnD5/N3iZtKJi3qx+uD
        80TR0gNx2e1rJTY0oeI0mVZ0GTOOzvz0xIEIuWtYuxTM83+3g1liSYx2O7mnj/NS
        CcpL0bilSL3QjarIZIAGosvL2D1UBx0Wl7pYVIWpgifBYpVI71IkD72oOGel4xUI
        KR02Z2dMm0OXpIshT+n8uDK1mlPK4LNawR3HmR2A+MY4uEyE8FujP3NNBKMu527Z
        wO7K+h3dEHamV4dXNfoHsaY6NPfs8QQvokQ=
        -----END CERTIFICATE-----
        """;

    @TempDir
    Path account;

    private final MockWebServer server = new MockWebServer();

    @BeforeEach
    void start() throws IOException {
        server.start();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private void mountAccount() throws IOException {
        Files.writeString(account.resolve("token"), "first\n");
        Files.writeString(account.resolve("ca.crt"), CA);
    }

    private String serverUrl() {
        return "http://" + server.getHostName() + ":" + server.getPort();
    }

    private void answer(String body) {
        server.enqueue(new MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build());
    }

    private static V1Pod readPod(ApiClient client) throws ApiException {
        return new CoreV1Api(client).readNamespacedPod("p", "ns").execute();
    }

    private String authorizationSent(ApiClient client) throws Exception {
        answer("{}");
        readPod(client);
        return server.takeRequest().getHeaders().get("Authorization");
    }

    @Test
    void inClusterUsesTheServiceAccountAndRereadsItsToken() throws Exception {
        mountAccount();

        ApiClient client = KubernetesClients.inCluster(IN_POD, account).orElseThrow().build();

        assertThat(client.getBasePath()).isEqualTo("https://10.0.0.1:443");
        assertThat(client.getSslCaCert()).isNotNull();
        client.setBasePath(serverUrl());
        assertThat(authorizationSent(client)).isEqualTo("Bearer first");
        Files.writeString(account.resolve("token"), "rotated\n");
        assertThat(authorizationSent(client)).isEqualTo("Bearer rotated");
    }

    @Test
    void bracketsAnIpv6ServiceHost() throws IOException {
        mountAccount();

        ClientBuilder builder = KubernetesClients.inCluster(
            Map.of("KUBERNETES_SERVICE_HOST", "fd00::1", "KUBERNETES_SERVICE_PORT", "443"), account).orElseThrow();

        assertThat(builder.getBasePath()).isEqualTo("https://[fd00::1]:443");
    }

    @Test
    void notInAClusterWithoutATokenOrServiceHost() throws IOException {
        assertThat(KubernetesClients.inCluster(IN_POD, account)).isEmpty();
        mountAccount();
        assertThat(KubernetesClients.inCluster(Map.of(), account)).isEmpty();
    }

    private Path kubeconfig() throws IOException {
        return Files.writeString(account.resolve("kubeconfig"), """
            apiVersion: v1
            kind: Config
            current-context: c
            contexts: [{name: c, context: {cluster: c, user: u}}]
            clusters: [{name: c, cluster: {server: "%s"}}]
            users: [{name: u, user: {token: from-file}}]
            """.formatted(serverUrl()));
    }

    @Test
    void aKubeconfigGivesTheServerAndCredentials() throws Exception {
        ApiClient client = KubernetesClients.create(kubeconfig());

        assertThat(client.getBasePath()).isEqualTo(serverUrl());
        assertThat(authorizationSent(client)).isEqualTo("Bearer from-file");
        assertThat(client.getHttpClient().pingIntervalMillis()).isEqualTo(30_000);
        assertThat(client.getHttpClient().readTimeoutMillis()).isEqualTo(10_000);
    }

    /** A cluster newer than the client sends fields it has never heard of. */
    @Test
    void aFieldTheClientDoesNotKnowIsSkipped() throws Exception {
        ApiClient client = KubernetesClients.create(kubeconfig());
        answer("""
            {"apiVersion":"v1","kind":"Pod","addedLater":1,
             "metadata":{"name":"p","alsoNew":{},"creationTimestamp":"2026-12-23T10:00:00Z"},
             "status":{"phase":"Running","newerStill":[]}}""");

        V1Pod pod = readPod(client);

        assertThat(pod.getStatus().getPhase()).isEqualTo("Running");
        assertThat(pod.getMetadata().getCreationTimestamp()).isNotNull();
    }
}
