package dev.orchard.vine;

import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.apis.CoreV1Api;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.util.ClientBuilder;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.SocketEffect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.net.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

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

        ApiClient client = inCluster(IN_POD, account).orElseThrow().build();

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

        ClientBuilder builder = inCluster(
            Map.of("KUBERNETES_SERVICE_HOST", "fd00::1", "KUBERNETES_SERVICE_PORT", "443"), account).orElseThrow();

        assertThat(builder.getBasePath()).isEqualTo("https://[fd00::1]:443");
    }

    @Test
    void notInAClusterWithoutATokenOrServiceHost() throws IOException {
        assertThat(inCluster(IN_POD, account)).isEmpty();
        mountAccount();
        assertThat(inCluster(Map.of(), account)).isEmpty();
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
    private Path kubeconfig(String name, String server, String clusterExtra) throws IOException {
        return Files.writeString(account.resolve(name), """
            apiVersion: v1
            kind: Config
            current-context: c
            contexts: [{name: c, context: {cluster: c, user: u}}]
            clusters: [{name: c, cluster: {server: "%s"%s}}]
            users: [{name: u, user: {}}]
            """.formatted(server, clusterExtra));
    }

    private void respond(int code, String... headers) {
        MockResponse.Builder response = new MockResponse.Builder().code(code)
            .addHeader("Content-Type", "application/json").body("{}");
        for (int i = 0; i < headers.length; i += 2) {
            response.addHeader(headers[i], headers[i + 1]);
        }
        server.enqueue(response.build());
    }

    private void drop() {
        server.enqueue(new MockResponse.Builder()
            .onResponseStart(new SocketEffect.CloseSocket(true, true, true)).build());
    }

    private CoreV1Api api() throws IOException {
        return new CoreV1Api(KubernetesClients.create(kubeconfig()));
    }

    @Test
    void everyMethodIsRetriedWhenThrottled() throws Exception {
        CoreV1Api api = api();
        respond(429);
        respond(201);
        api.createNamespacedPod("ns", new V1Pod()).execute();

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void readsAndDeletesAreRetriedAfterAServerErrorOrDroppedConnection() throws Exception {
        CoreV1Api api = api();
        respond(503);
        drop();
        respond(200);
        api.readNamespacedPod("p", "ns").execute();
        respond(500);
        respond(200);
        api.deleteNamespacedPod("p", "ns").execute();

        assertThat(server.getRequestCount()).isEqualTo(5);
    }

    @Test
    void aCreateIsNotRepeatedAfterAServerError() throws Exception {
        CoreV1Api api = api();
        respond(503);
        respond(201);

        assertThatThrownBy(() -> api.createNamespacedPod("ns", new V1Pod()).execute())
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(503));
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void aCreateIsNotRepeatedAfterADroppedConnection() throws Exception {
        CoreV1Api api = api();
        drop();
        respond(201);

        assertThatThrownBy(() -> api.createNamespacedPod("ns", new V1Pod()).execute())
            .isInstanceOf(ApiException.class);
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void retryAfterIsHonoured() throws Exception {
        CoreV1Api api = api();
        respond(429, "Retry-After", "1");
        respond(200);
        long started = System.nanoTime();

        api.readNamespacedPod("p", "ns").execute();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void retryingGivesUp() throws Exception {
        CoreV1Api api = api();
        for (int i = 0; i < 10; i++) {
            respond(503);
        }

        assertThatThrownBy(() -> api.readNamespacedPod("p", "ns").execute())
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(503));
        assertThat(server.getRequestCount()).isEqualTo(6);
    }

    /** Waiting less than the server asked would only be refused again. */
    @Test
    void aWaitLongerThanTheBudgetIsNotStarted() throws Exception {
        CoreV1Api api = api();
        respond(429, "Retry-After", "60");

        assertThatThrownBy(() -> api.readNamespacedPod("p", "ns").execute())
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(429));
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    /** A cluster that only the proxy, here the mock server, can reach. */
    private static final String UNREACHABLE = "http://cluster.invalid:6443";

    private String targetOfRead(ApiClient client) throws Exception {
        respond(200);
        readPod(client);
        return server.takeRequest().getRequestLine();
    }

    @Test
    void aKubeconfigProxyUrlIsUsed() throws Exception {
        Path config = kubeconfig("proxied", UNREACHABLE, ", proxy-url: \"" + serverUrl() + "\"");

        assertThat(targetOfRead(KubernetesClients.create(config))).contains(UNREACHABLE);
    }

    @Test
    void theEnvironmentsProxyIsUsedForItsKubeconfig() throws Exception {
        Path config = kubeconfig("plain", UNREACHABLE, "");

        ApiClient client = createWithEnv(null,
            Map.of("KUBECONFIG", config.toString(), "HTTP_PROXY", serverUrl()));

        assertThat(targetOfRead(client)).contains(UNREACHABLE);
    }

    @Test
    void proxyCredentialsAreOfferedWhenAskedFor() throws Exception {
        Path config = kubeconfig("plain", UNREACHABLE, "");
        ApiClient client = createWithEnv(null, Map.of("KUBECONFIG", config.toString(),
            "HTTP_PROXY", "http://me:secret@" + server.getHostName() + ":" + server.getPort()));
        respond(407, "Proxy-Authenticate", "Basic realm=p");
        respond(200);

        readPod(client);

        server.takeRequest();
        assertThat(server.takeRequest().getHeaders().get("Proxy-Authorization")).isEqualTo("Basic bWU6c2VjcmV0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"cluster.invalid", ".invalid", "other, invalid"})
    void noProxyHostsAreReachedDirectly(String noProxy) throws Exception {
        Path config = kubeconfig("plain", UNREACHABLE, "");

        ApiClient client = createWithEnv(null,
            Map.of("KUBECONFIG", config.toString(), "HTTP_PROXY", serverUrl(), "NO_PROXY", noProxy));

        assertThat(client.getHttpClient().proxy()).isEqualTo(Proxy.NO_PROXY);
    }

    @Test
    void noProxyMayNameAnAddressBlock() throws Exception {
        Path config = kubeconfig("plain", "http://10.1.2.3:6443", "");

        ApiClient client = createWithEnv(null,
            Map.of("KUBECONFIG", config.toString(), "HTTP_PROXY", serverUrl(), "NO_PROXY", "10.0.0.0/8"));

        assertThat(client.getHttpClient().proxy()).isEqualTo(Proxy.NO_PROXY);
    }

    @Test
    void anExplicitKubeconfigIgnoresTheEnvironmentsProxy() throws Exception {
        ApiClient client = createWithEnv(kubeconfig("plain", UNREACHABLE, ""),
            Map.of("HTTP_PROXY", serverUrl()));

        assertThat(client.getHttpClient().proxy()).isNull();
    }

    @Test
    void theFirstKubeconfigThatExistsIsUsed() {
        String listed = account.resolve("absent") + File.pathSeparator + "" + File.pathSeparator
            + assertDoesNotThrow(() -> kubeconfig("second", UNREACHABLE, ""));

        ApiClient client = createWithEnv(null, Map.of("KUBECONFIG", listed));

        assertThat(client.getBasePath()).isEqualTo(UNREACHABLE);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "http://me:hunter2 x@proxy:3128", "http://me:hunter2#x@proxy:3128", "http://me:hunter2@proxy",
        "http://me:hunter2@proxy:99999", "me:hunter2@pro xy:3128"})
    void aMalformedProxyIsReportedWithoutItsPassword(String proxy) throws Exception {
        Path config = kubeconfig("plain", UNREACHABLE, "");

        assertThatThrownBy(() -> createWithEnv(null,
                Map.of("KUBECONFIG", config.toString(), "HTTP_PROXY", proxy)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasNoCause()
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain("hunter2"));
    }

    @Test
    void aServerThatDoesNotAnswerIsAskedOnce() throws Exception {
        ApiClient client = KubernetesClients.create(kubeconfig());
        client.setHttpClient(client.getHttpClient().newBuilder().readTimeout(Duration.ofMillis(300)).build());

        // nothing is enqueued, so the server holds the request
        assertThatThrownBy(() -> readPod(client)).isInstanceOf(ApiException.class);

        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void theTimeAttemptsTakeCountsAgainstTheBudget() throws Exception {
        CoreV1Api api = api();
        for (int i = 0; i < 6; i++) {
            server.enqueue(new MockResponse.Builder().code(503).headersDelay(3, TimeUnit.SECONDS).build());
        }

        assertThatThrownBy(() -> api.readNamespacedPod("p", "ns").execute()).isInstanceOf(ApiException.class);

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    private Proxy proxyFor(String apiServer, String noProxy) throws IOException {
        Path config = kubeconfig("plain", apiServer, "");
        return createWithEnv(null,
            Map.of("KUBECONFIG", config.toString(), "HTTP_PROXY", serverUrl(), "NO_PROXY", noProxy))
            .getHttpClient().proxy();
    }

    @ParameterizedTest
    @CsvSource({
        "http://110.0.0.1:6443, 10.0.0.1",
        "http://10.0.0.1:6443, 0.0.1",
        "http://notexample.com:6443, example.com",
        "http://notexample.com:6443, .example.com",
    })
    void noProxyDoesNotMatchPartOfALabel(String apiServer, String noProxy) throws IOException {
        assertThat(proxyFor(apiServer, noProxy)).isNotEqualTo(Proxy.NO_PROXY);
    }

    @ParameterizedTest
    @CsvSource({
        "http://10.0.0.1:6443, 10.0.0.1",
        "http://example.com:6443, example.com",
        "http://api.example.com:6443, example.com",
        "http://API.Example.com:6443, .example.com",
    })
    void noProxyMatchesAHostOrTheDomainItIsIn(String apiServer, String noProxy) throws IOException {
        assertThat(proxyFor(apiServer, noProxy)).isEqualTo(Proxy.NO_PROXY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:6443", "http://127.0.0.1:6443", "http://127.8.9.1:6443",
        "http://[::1]:6443"})
    void aLoopbackApiServerIsNeverProxied(String apiServer) throws IOException {
        assertThat(proxyFor(apiServer, "")).isEqualTo(Proxy.NO_PROXY);
    }

    /** The private overload that takes the environment, with WebSocket pings off. */
    private static ApiClient createWithEnv(Path kubeconfig, Map<String, String> env) {
        return ReflectionTestUtils.invokeMethod(KubernetesClients.class, "create", kubeconfig, Duration.ZERO, env);
    }

    private static Optional<ClientBuilder> inCluster(Map<String, String> env, Path serviceAccount) {
        return ReflectionTestUtils.invokeMethod(KubernetesClients.class, "inCluster", env, serviceAccount);
    }

}
