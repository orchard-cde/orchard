package dev.orchard.trowel.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.orchard.trowel.auth.NoAuthProvider;
import dev.orchard.trowel.client.OrchardClient.BeeResponse;
import dev.orchard.trowel.client.OrchardClient.GroveResponse;
import dev.orchard.trowel.client.OrchardClient.HealthResponse;
import dev.orchard.trowel.client.OrchardClient.ProviderInstanceRequest;
import dev.orchard.trowel.client.OrchardClient.ProviderInstanceResponse;
import dev.orchard.trowel.client.OrchardClient.SshPublicKeyResponse;
import dev.orchard.trowel.client.OrchardClient.SwarmStatusResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrchardClientTest {

    static HttpServer server;
    static OrchardClient client;
    static OrchardClient authClient;
    static final String TEST_TOKEN = "test-token";

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.start();
        int port = server.getAddress().getPort();
        client = new OrchardClient("http://localhost:" + port, new NoAuthProvider());
        authClient = new OrchardClient("http://localhost:" + port, () -> "Bearer " + TEST_TOKEN);
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @AfterEach
    void removeHandlers() {
        try { server.removeContext("/api/groves"); } catch (IllegalArgumentException ignored) {}
        try { server.removeContext("/api/health"); } catch (IllegalArgumentException ignored) {}
        try { server.removeContext("/api/me"); } catch (IllegalArgumentException ignored) {}
        try { server.removeContext("/api/ssh-keys"); } catch (IllegalArgumentException ignored) {}
        try { server.removeContext("/api/nursery/providers"); } catch (IllegalArgumentException ignored) {}
    }

    // -- provider instance tests --

    private static final String PROVIDER_ID = "7c9e6679-7425-40de-944b-e07fc1f90ae7";
    private static final String PROVIDER_JSON = "{\"id\":\"" + PROVIDER_ID + "\",\"type\":\"container\","
        + "\"name\":\"local\",\"config\":{\"socket\":\"/run/podman.sock\",\"opt\":null,\"nested\":{\"a\":\"b\"}},"
        + "\"isDefault\":true,\"version\":1,\"createdAt\":\"2026-12-01T10:00:00Z\",\"updatedAt\":\"2026-12-01T11:00:00Z\"}";

    @Test
    void listProviders_sendsGetAndParsesList() throws Exception {
        server.createContext("/api/nursery/providers", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/nursery/providers");
            respond(exchange, 200, "[" + PROVIDER_JSON + "]");
        });

        List<ProviderInstanceResponse> providers = client.listProviders();

        assertThat(providers).hasSize(1);
        assertThat(providers.get(0).id()).isEqualTo(UUID.fromString(PROVIDER_ID));
        assertThat(providers.get(0).type()).isEqualTo("container");
        assertThat(providers.get(0).name()).isEqualTo("local");
        assertThat(providers.get(0).config()).containsEntry("socket", "/run/podman.sock").containsEntry("opt", null);
        assertThat(providers.get(0).createdAt()).isNotNull();
        assertThat(providers.get(0).updatedAt()).isNotNull();
    }

    @Test
    void getProvider_sendsGetToIdPath() throws Exception {
        server.createContext("/api/nursery/providers", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/nursery/providers/" + PROVIDER_ID);
            respond(exchange, 200, PROVIDER_JSON);
        });

        ProviderInstanceResponse provider = client.getProvider(UUID.fromString(PROVIDER_ID));

        assertThat(provider.name()).isEqualTo("local");
        assertThat(provider.config()).containsKey("nested");
    }

    @Test
    void createProvider_sendsPostWithBody() throws Exception {
        server.createContext("/api/nursery/providers", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/nursery/providers");
            assertThat(exchange.getRequestHeaders().getFirst("Content-Type")).isEqualTo("application/json");
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(body).contains("\"name\":\"local\"");
            assertThat(body).contains("\"type\":\"container\"");
            assertThat(body).contains("\"socket\":\"/run/podman.sock\"");
            respond(exchange, 201, PROVIDER_JSON);
        });

        ProviderInstanceResponse created = client.createProvider(
            new ProviderInstanceRequest("local", "container", Map.of("socket", "/run/podman.sock")));

        assertThat(created.id()).isEqualTo(UUID.fromString(PROVIDER_ID));
    }

    @Test
    void createProvider_serverError_throwsIOExceptionWithBody() {
        server.createContext("/api/nursery/providers", exchange ->
            respond(exchange, 409, "{\"message\":\"provider name already exists\"}"));

        assertThatThrownBy(() -> client.createProvider(new ProviderInstanceRequest("local", "container", Map.of())))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("409")
            .hasMessageContaining("provider name already exists");
    }

    @Test
    void updateProvider_sendsPutWithBodyToIdPath() throws Exception {
        server.createContext("/api/nursery/providers", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("PUT");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/nursery/providers/" + PROVIDER_ID);
            assertThat(exchange.getRequestHeaders().getFirst("Content-Type")).isEqualTo("application/json");
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(body).contains("\"name\":\"renamed\"");
            assertThat(body).contains("\"type\":\"container\"");
            respond(exchange, 200, PROVIDER_JSON);
        });

        ProviderInstanceResponse updated = client.updateProvider(UUID.fromString(PROVIDER_ID),
            new ProviderInstanceRequest("renamed", "container", Map.of()));

        assertThat(updated.type()).isEqualTo("container");
    }

    @Test
    void deleteProvider_sendsDeleteToIdPath() throws Exception {
        server.createContext("/api/nursery/providers", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("DELETE");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/nursery/providers/" + PROVIDER_ID);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });

        client.deleteProvider(UUID.fromString(PROVIDER_ID));
    }

    // -- plantGrove tests --

    @Test
    void plantGrove_sendsPostWithCorrectBodyAndHeaders() throws Exception {
        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestHeaders().getFirst("Content-Type")).isEqualTo("application/json");
            assertThat(exchange.getRequestHeaders().getFirst("X-Cultivator-Id")).isNull();

            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(body).contains("\"repositoryUrl\":\"https://github.com/test/repo\"");
            assertThat(body).contains("\"branch\":\"main\"");
            assertThat(body).contains("\"name\":\"my-grove\"");
            assertThat(body).contains("\"machineSize\":\"small\"");

            respond(exchange, 201, GROVE_JSON);
        });

        GroveResponse grove = client.plantGrove("https://github.com/test/repo", "main", "my-grove", "small", "auto", null);

        assertThat(grove.id()).isEqualTo(UUID.fromString("11111111-1111-1111-1111-111111111111"));
        assertThat(grove.name()).isEqualTo("my-grove");
        assertThat(grove.repositoryUrl()).isEqualTo("https://github.com/test/repo");
        assertThat(grove.branch()).isEqualTo("main");
        assertThat(grove.state()).isEqualTo("PLANTING");
    }

    @Test
    void deserializesContainerPlotWithNullInts() throws Exception {
        server.createContext("/api/groves", exchange -> respond(exchange, 201, """
            {
              "id": "11111111-1111-1111-1111-111111111111",
              "name": "c-grove",
              "repositoryUrl": "https://github.com/test/repo",
              "branch": "main",
              "state": "FLOURISHING",
              "plot": {
                "kind": "CONTAINER",
                "id": "22222222-2222-2222-2222-222222222222",
                "state": "FLOURISHING",
                "providerId": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                "host": null,
                "sshPort": null,
                "cpuCores": null,
                "memoryMb": 512,
                "diskGb": null,
                "runtime": "docker"
              },
              "fruits": []
            }
            """));

        GroveResponse grove = client.plantGrove("https://github.com/test/repo", "main", "c-grove", "small", "auto", null);

        assertThat(grove.plot().kind()).isEqualTo("CONTAINER");
        assertThat(grove.plot().runtime()).isEqualTo("docker");
        assertThat(grove.plot().host()).isNull();
        assertThat(grove.plot().sshPort()).isNull();
        assertThat(grove.plot().cpuCores()).isNull();
        assertThat(grove.plot().diskGb()).isNull();
        assertThat(grove.plot().memoryMb()).isEqualTo(512);
    }

    @Test
    void deserializesVmPlotWithNullHostAndPort() throws Exception {
        server.createContext("/api/groves", exchange -> respond(exchange, 201, """
            {
              "id": "11111111-1111-1111-1111-111111111111",
              "name": "g",
              "repositoryUrl": "https://github.com/test/repo",
              "branch": "main",
              "state": "PLANTING",
              "plot": {
                "kind": "VM",
                "id": "22222222-2222-2222-2222-222222222222",
                "state": "GERMINATING",
                "providerId": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                "host": null,
                "sshPort": null,
                "cpuCores": 2,
                "memoryMb": 4096,
                "diskGb": 50,
                "runtime": null
              },
              "fruits": []
            }
            """));

        GroveResponse grove = client.plantGrove("https://github.com/test/repo", "main", "g", "small", "auto", null);

        assertThat(grove.plot().kind()).isEqualTo("VM");
        assertThat(grove.plot().host()).isNull();
        assertThat(grove.plot().sshPort()).isNull();
        assertThat(grove.plot().cpuCores()).isEqualTo(2);
    }

    @Test
    void plantGrove_deserializesPlotAndFruits() throws Exception {
        server.createContext("/api/groves", exchange -> respond(exchange, 201, GROVE_JSON));

        GroveResponse grove = client.plantGrove("https://github.com/test/repo", "main", "my-grove", "small", "auto", null);

        assertThat(grove.plot()).isNotNull();
        assertThat(grove.plot().kind()).isEqualTo("VM");
        assertThat(grove.plot().host()).isEqualTo("192.168.1.100");
        assertThat(grove.plot().sshPort()).isEqualTo(22);
        assertThat(grove.plot().cpuCores()).isEqualTo(2);
        assertThat(grove.plot().memoryMb()).isEqualTo(4096);

        assertThat(grove.fruits()).hasSize(1);
        assertThat(grove.fruits().getFirst().containerName()).isEqualTo("devcontainer");
        assertThat(grove.fruits().getFirst().state()).isEqualTo("RIPENING");
    }

    @Test
    void plantGrove_throwsOnServerError() {
        server.createContext("/api/groves", exchange -> respond(exchange, 500, "{\"error\":\"internal\"}"));

        assertThatThrownBy(() -> client.plantGrove("https://github.com/test/repo", "main", "n", "small", "auto", null))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("500");
    }

    @Test
    void plantGrove_throwsOnValidationError() {
        server.createContext("/api/groves", exchange -> respond(exchange, 400, "{\"error\":\"bad request\"}"));

        assertThatThrownBy(() -> client.plantGrove("", "main", null, "small", "auto", null))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("400");
    }

    // -- Authentication header tests --

    @Test
    void plantGrove_attachesAuthorizationHeaderWhenAuthProviderProvidesOne() throws Exception {
        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer " + TEST_TOKEN);
            respond(exchange, 201, GROVE_JSON);
        });

        GroveResponse grove = authClient.plantGrove("https://github.com/test/repo", "main", "my-grove", "small", "auto", null);

        assertThat(grove.id()).isEqualTo(UUID.fromString("11111111-1111-1111-1111-111111111111"));
    }

    @Test
    void plantGrove_omitsAuthorizationHeaderWhenAuthProviderReturnsNull() throws Exception {
        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
            respond(exchange, 201, GROVE_JSON);
        });

        GroveResponse grove = client.plantGrove("https://github.com/test/repo", "main", "my-grove", "small", "auto", null);

        assertThat(grove.id()).isEqualTo(UUID.fromString("11111111-1111-1111-1111-111111111111"));
    }

    // -- listGroves tests --

    @Test
    void listGroves_sendsGetWithCorrectHeaders() throws Exception {
        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");

            respond(exchange, 200, "[" + GROVE_JSON + "]");
        });

        List<GroveResponse> groves = client.listGroves();

        assertThat(groves).hasSize(1);
        assertThat(groves.getFirst().name()).isEqualTo("my-grove");
    }

    @Test
    void listGroves_handlesEmptyList() throws Exception {
        server.createContext("/api/groves", exchange -> respond(exchange, 200, "[]"));

        List<GroveResponse> groves = client.listGroves();

        assertThat(groves).isEmpty();
    }

    // -- getGrove tests --

    @Test
    void getGrove_sendsGetToCorrectPath() throws Exception {
        UUID groveId = UUID.fromString("11111111-1111-1111-1111-111111111111");

        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/groves/" + groveId);

            respond(exchange, 200, GROVE_JSON);
        });

        GroveResponse grove = client.getGrove(groveId);

        assertThat(grove.id()).isEqualTo(groveId);
        assertThat(grove.state()).isEqualTo("PLANTING");
    }

    @Test
    void getGrove_throwsOnNotFound() {
        server.createContext("/api/groves", exchange -> respond(exchange, 404, "{\"error\":\"not found\"}"));

        assertThatThrownBy(() -> client.getGrove(UUID.randomUUID()))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("404");
    }

    // -- clearGrove tests --

    @Test
    void clearGrove_sendsDeleteToCorrectPath() throws Exception {
        UUID groveId = UUID.fromString("11111111-1111-1111-1111-111111111111");

        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("DELETE");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/groves/" + groveId);

            respond(exchange, 204, "");
        });

        client.clearGrove(groveId);
        // No exception = success for 204
    }

    @Test
    void clearGrove_throwsOnNotFound() {
        server.createContext("/api/groves", exchange -> respond(exchange, 404, "{\"error\":\"not found\"}"));

        assertThatThrownBy(() -> client.clearGrove(UUID.randomUUID()))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("404");
    }

    // -- checkHealth tests --

    @Test
    void checkHealth_sendsGetAndDeserializesResponse() throws Exception {
        server.createContext("/api/health", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            // Health endpoint should NOT require auth header
            respond(exchange, 200, """
                {"status":"healthy","name":"Orchard","version":"0.1.0-SNAPSHOT"}
                """);
        });

        HealthResponse health = client.checkHealth();

        assertThat(health.status()).isEqualTo("healthy");
        assertThat(health.name()).isEqualTo("Orchard");
        assertThat(health.version()).isEqualTo("0.1.0-SNAPSHOT");
    }

    // -- installBee tests --

    @Test
    void installBee_sendsPostWithCorrectBodyAndHeaders() throws Exception {
        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestHeaders().getFirst("Content-Type")).isEqualTo("application/json");

            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(body).contains("\"beeType\":\"OPENCODE\"");
            assertThat(body).contains("\"version\":\"latest\"");

            respond(exchange, 201, BEE_JSON);
        });

        BeeResponse bee = client.installBee(UUID.fromString("11111111-1111-1111-1111-111111111111"), "OPENCODE", "latest");

        assertThat(bee.id()).isEqualTo(UUID.fromString("44444444-4444-4444-4444-444444444444"));
        assertThat(bee.type()).isEqualTo("OPENCODE");
        assertThat(bee.state()).isEqualTo("HIBERNATING");
    }

    @Test
    void installBee_throwsOnValidationError() {
        server.createContext("/api/groves", exchange -> respond(exchange, 400, "{\"error\":\"bad request\"}"));

        assertThatThrownBy(() -> client.installBee(UUID.randomUUID(), "OPENCODE", null))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("400");
    }

    // -- listBees tests --

    @Test
    void listBees_sendsGetToCorrectPath() throws Exception {
        UUID groveId = UUID.fromString("11111111-1111-1111-1111-111111111111");

        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/groves/" + groveId + "/bees");

            respond(exchange, 200, "[" + BEE_JSON + "]");
        });

        List<BeeResponse> bees = client.listBees(groveId);

        assertThat(bees).hasSize(1);
        assertThat(bees.getFirst().type()).isEqualTo("OPENCODE");
    }

    @Test
    void listBees_handlesEmptyList() throws Exception {
        server.createContext("/api/groves", exchange -> respond(exchange, 200, "[]"));

        List<BeeResponse> bees = client.listBees(UUID.randomUUID());

        assertThat(bees).isEmpty();
    }

    // -- showBee tests --

    @Test
    void showBee_sendsGetToCorrectPath() throws Exception {
        UUID groveId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID beeId = UUID.fromString("44444444-4444-4444-4444-444444444444");

        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/groves/" + groveId + "/bees/" + beeId);

            respond(exchange, 200, BEE_JSON);
        });

        BeeResponse bee = client.showBee(groveId, beeId);

        assertThat(bee.id()).isEqualTo(beeId);
        assertThat(bee.state()).isEqualTo("HIBERNATING");
    }

    @Test
    void showBee_throwsOnNotFound() {
        server.createContext("/api/groves", exchange -> respond(exchange, 404, "{\"error\":\"not found\"}"));

        assertThatThrownBy(() -> client.showBee(UUID.randomUUID(), UUID.randomUUID()))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("404");
    }

    // -- wakeBee / smokeBee tests --

    @Test
    void wakeBee_sendsPostToCorrectPath() throws Exception {
        UUID groveId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID beeId = UUID.fromString("44444444-4444-4444-4444-444444444444");

        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/groves/" + groveId + "/bees/" + beeId + "/actions/wake");

            respond(exchange, 200, BEE_JSON.replace("\"HIBERNATING\"", "\"BUZZING\""));
        });

        BeeResponse bee = client.wakeBee(groveId, beeId);

        assertThat(bee.state()).isEqualTo("BUZZING");
    }

    @Test
    void smokeBee_sendsPostToCorrectPath() throws Exception {
        UUID groveId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID beeId = UUID.fromString("44444444-4444-4444-4444-444444444444");

        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/groves/" + groveId + "/bees/" + beeId + "/actions/smoke");

            respond(exchange, 200, BEE_JSON.replace("\"HIBERNATING\"", "\"SMOKED\""));
        });

        BeeResponse bee = client.smokeBee(groveId, beeId);

        assertThat(bee.state()).isEqualTo("SMOKED");
    }

    // -- getSwarmStatus tests --

    @Test
    void getSwarmStatus_sendsGetAndDeserializesResponse() throws Exception {
        UUID groveId = UUID.fromString("11111111-1111-1111-1111-111111111111");

        server.createContext("/api/groves", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/groves/" + groveId + "/bees/status");

            respond(exchange, 200, """
                {"groveId":"11111111-1111-1111-1111-111111111111","totalBees":2,"byState":{"HIBERNATING":1,"BUZZING":1}}
                """);
        });

        SwarmStatusResponse status = client.getSwarmStatus(groveId);

        assertThat(status.totalBees()).isEqualTo(2);
        assertThat(status.byState()).containsEntry("HIBERNATING", 1);
        assertThat(status.byState()).containsEntry("BUZZING", 1);
    }

    // -- baseUrl normalization --

    @Test
    void client_handlesTrailingSlashInBaseUrl() throws Exception {
        int port = server.getAddress().getPort();
        OrchardClient slashClient = new OrchardClient("http://localhost:" + port + "/", new NoAuthProvider());

        server.createContext("/api/health", exchange ->
            respond(exchange, 200, """
                {"status":"healthy","name":"Orchard","version":"0.1.0"}
                """)
        );

        HealthResponse health = slashClient.checkHealth();
        assertThat(health.status()).isEqualTo("healthy");
    }

    @Test
    void primaryFruit_returnsFirstFruit() throws Exception {
        server.createContext("/api/groves", exchange -> respond(exchange, 200, GROVE_JSON));

        GroveResponse grove = client.getGrove(UUID.fromString("11111111-1111-1111-1111-111111111111"));

        assertThat(grove.primaryFruit()).isNotNull();
        assertThat(grove.primaryFruit().containerName()).isEqualTo("devcontainer");
    }

    @Test
    void primaryFruit_returnsNullWhenNoFruits() throws Exception {
        server.createContext("/api/groves", exchange -> respond(exchange, 200, """
            {
              "id": "11111111-1111-1111-1111-111111111111",
              "name": "empty-grove",
              "repositoryUrl": "https://github.com/test/repo",
              "branch": "main",
              "state": "PREPARING",
              "fruits": []
            }
            """));

        GroveResponse grove = client.getGrove(UUID.fromString("11111111-1111-1111-1111-111111111111"));

        assertThat(grove.primaryFruit()).isNull();
    }

    // -- getCurrentCultivator tests --

    @Test
    void getCurrentCultivator_sendsAuthenticatedGetAndDeserializesResponse() throws Exception {
        server.createContext("/api/me", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer " + TEST_TOKEN);

            respond(exchange, 200, """
                {"id":"cult-uuid-123","email":"test@example.com","displayName":"Test Cultivator"}
                """);
        });

        OrchardClient.CultivatorResponse cultivator = authClient.getCurrentCultivator();

        assertThat(cultivator.id()).isEqualTo("cult-uuid-123");
        assertThat(cultivator.displayName()).isEqualTo("Test Cultivator");
        assertThat(cultivator.email()).isEqualTo("test@example.com");
    }

    @Test
    void getCurrentCultivator_throwsOnUnauthorized() {
        server.createContext("/api/me", exchange ->
            respond(exchange, 401, "{\"error\":\"unauthorized\"}")
        );

        assertThatThrownBy(() -> authClient.getCurrentCultivator())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("401");
    }

    // -- getAuthConfig tests --

    @Test
    void getAuthConfig_sendsUnauthenticatedGetAndDeserializesIssuer() throws Exception {
        server.createContext("/api/auth/config", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
            respond(exchange, 200, "{\"issuer\":\"https://fence.example.test\"}");
        });

        assertThat(authClient.getAuthConfig().issuer()).isEqualTo("https://fence.example.test");
    }

    // -- registerSshPublicKey tests --

    @Test
    void registerSshPublicKey_sendsPostWithCorrectBodyAndHeaders() throws Exception {
        server.createContext("/api/ssh-keys", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestHeaders().getFirst("Content-Type")).isEqualTo("application/json");

            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(body).contains("\"name\":\"laptop\"");
            assertThat(body).contains("\"publicKey\":\"ssh-ed25519 AAAA\"");

            respond(exchange, 201, SSH_KEY_JSON);
        });

        SshPublicKeyResponse key = client.registerSshPublicKey("laptop", "ssh-ed25519 AAAA");

        assertThat(key.id()).isEqualTo(UUID.fromString("55555555-5555-5555-5555-555555555555"));
        assertThat(key.name()).isEqualTo("laptop");
        assertThat(key.fingerprint()).isEqualTo("SHA256:abc");
    }

    @Test
    void registerSshPublicKey_throwsOnValidationError() {
        server.createContext("/api/ssh-keys", exchange -> respond(exchange, 400, "{\"error\":\"bad request\"}"));

        assertThatThrownBy(() -> client.registerSshPublicKey("", ""))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("400");
    }

    // -- listSshPublicKeys tests --

    @Test
    void listSshPublicKeys_sendsGetToCorrectPath() throws Exception {
        server.createContext("/api/ssh-keys", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/ssh-keys");

            respond(exchange, 200, "[" + SSH_KEY_JSON + "]");
        });

        List<SshPublicKeyResponse> keys = client.listSshPublicKeys();

        assertThat(keys).hasSize(1);
        assertThat(keys.getFirst().name()).isEqualTo("laptop");
    }

    @Test
    void listSshPublicKeys_handlesEmptyList() throws Exception {
        server.createContext("/api/ssh-keys", exchange -> respond(exchange, 200, "[]"));

        List<SshPublicKeyResponse> keys = client.listSshPublicKeys();

        assertThat(keys).isEmpty();
    }

    // -- deleteSshPublicKey tests --

    @Test
    void deleteSshPublicKey_sendsDeleteToCorrectPath() throws Exception {
        UUID keyId = UUID.fromString("55555555-5555-5555-5555-555555555555");

        server.createContext("/api/ssh-keys", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("DELETE");
            assertThat(exchange.getRequestURI().getPath()).isEqualTo("/api/ssh-keys/" + keyId);

            respond(exchange, 204, "");
        });

        client.deleteSshPublicKey(keyId);
        // No exception = success for 204
    }

    @Test
    void deleteSshPublicKey_throwsOnNotFound() {
        server.createContext("/api/ssh-keys", exchange -> respond(exchange, 404, "{\"error\":\"not found\"}"));

        assertThatThrownBy(() -> client.deleteSshPublicKey(UUID.randomUUID()))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("404");
    }

    // -- Helpers --

    private static void respond(HttpExchange exchange, int statusCode, String body) {
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            }
            exchange.close();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    static final String GROVE_JSON = """
        {
          "id": "11111111-1111-1111-1111-111111111111",
          "name": "my-grove",
          "repositoryUrl": "https://github.com/test/repo",
          "branch": "main",
          "commitSha": "abc123",
          "state": "PLANTING",
          "sshConnectionString": "ssh user@192.168.1.100",
          "plot": {
            "kind": "VM",
            "id": "22222222-2222-2222-2222-222222222222",
            "state": "FLOURISHING",
            "providerId": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
            "host": "192.168.1.100",
            "sshPort": 22,
            "cpuCores": 2,
            "memoryMb": 4096,
            "diskGb": 50,
            "runtime": null
          },
          "fruits": [
            {
              "id": "33333333-3333-3333-3333-333333333333",
              "state": "RIPENING",
              "containerId": "abc123def456",
              "containerName": "devcontainer",
              "serviceName": "app"
            }
          ],
          "plantedAt": "2026-02-26T10:00:00Z",
          "lastAccessedAt": "2026-02-26T10:05:00Z"
        }
        """;

    static final String BEE_JSON = """
        {
          "id": "44444444-4444-4444-4444-444444444444",
          "groveId": "11111111-1111-1111-1111-111111111111",
          "type": "OPENCODE",
          "state": "HIBERNATING",
          "processId": null,
          "hatchedAt": "2026-07-18T10:30:00Z",
          "startedAt": null,
          "stoppedAt": null
        }
        """;

    static final String SSH_KEY_JSON = """
        {
          "id": "55555555-5555-5555-5555-555555555555",
          "name": "laptop",
          "publicKey": "ssh-ed25519 AAAA",
          "fingerprint": "SHA256:abc",
          "createdAt": "2026-08-03T00:00:00Z"
        }
        """;
}
