package dev.orchard.gateway.api;

import dev.orchard.core.model.GatewayRoute;
import dev.orchard.gateway.auth.FenceTokenClient;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * HTTP client for trellis /api/gateway/**. Authenticates with the gateway's
 * client_credentials service token (fence), injected by the bearer interceptor.
 * 404 (unknown grove) and 409 (exists but not routable) both mean "no route".
 * Wired as a bean in {@code HttpClientConfig} (not component-scanned to avoid a duplicate/circular bean).
 */
public class TrellisApiClient {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    public TrellisApiClient(RestClient restClient, ObjectMapper objectMapper) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
    }

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /** Builds a RestClient with a bearer-token interceptor that refreshes the token transparently. */
    public static RestClient buildRestClient(String baseUrl, FenceTokenClient tokenClient) {
        return buildRestClient(baseUrl, tokenClient, REQUEST_TIMEOUT);
    }

    /** As above, giving up on a server that does not connect or answer within {@code timeout}. */
    static RestClient buildRestClient(String baseUrl, FenceTokenClient tokenClient, Duration timeout) {
        return buildRestClient(RestClient.builder().requestFactory(requestFactory(timeout)), baseUrl, tokenClient);
    }

    /** An HTTP client that cannot hang a caller forever. */
    public static ClientHttpRequestFactory requestFactory() {
        return requestFactory(REQUEST_TIMEOUT);
    }

    private static ClientHttpRequestFactory requestFactory(Duration timeout) {
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(timeout).build());
        requests.setReadTimeout(timeout);
        return requests;
    }

    /** Same as {@link #buildRestClient(String, FenceTokenClient)}, but against a caller-supplied builder (tests bind a mock server to it first). */
    public static RestClient buildRestClient(RestClient.Builder builder, String baseUrl, FenceTokenClient tokenClient) {
        return builder
                .baseUrl(baseUrl)
                .requestInterceptor((request, body, execution) -> {
                    request.getHeaders().setBearerAuth(tokenClient.accessToken());
                    return execution.execute(request, body);
                })
                .build();
    }

    public Optional<GatewayRoute> resolveGrove(UUID groveId) {
        return restClient.get()
                .uri("/api/gateway/groves/{id}", groveId)
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    if (status == 200) {
                        return Optional.of(objectMapper.readValue(response.getBody(), GatewayRoute.class));
                    }
                    if (status == 404 || status == 409) {
                        return Optional.<GatewayRoute>empty();
                    }
                    throw new IllegalStateException("Unexpected status " + status + " from trellis");
                });
    }

    public Optional<GatewayRoute> authorizeOwner(UUID groveId, String email) {
        return restClient.post()
                .uri("/api/gateway/authorize-owner")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("groveId", groveId, "email", email))
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    if (status == 200) {
                        return Optional.of(objectMapper.readValue(response.getBody(), GatewayRoute.class));
                    }
                    if (status == 400 || status == 403 || status == 404) {
                        return Optional.<GatewayRoute>empty();
                    }
                    throw new IllegalStateException("Unexpected status " + status + " from trellis");
                });
    }

    /** Whether an acorn daemon may connect for a grove: still exists and not being cleared. */
    public enum AgentStatus {
        ALLOWED, CLEARED, UNKNOWN
    }

    /**
     * Asks trellis whether an acorn daemon may (still) connect for this grove.
     * 204 is allowed, 403 is a grove that is clearing/cleared/orphaned, 404 is
     * unknown. Any other answer — or trellis being unreachable — throws, so a
     * caller never treats "could not ask" as permission.
     */
    public AgentStatus agentStatus(UUID groveId) {
        return restClient.get()
                .uri("/api/gateway/groves/{id}/agent", groveId)
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    if (status == 204) {
                        return AgentStatus.ALLOWED;
                    }
                    if (status == 403) {
                        return AgentStatus.CLEARED;
                    }
                    if (status == 404) {
                        return AgentStatus.UNKNOWN;
                    }
                    throw new IllegalStateException("Unexpected status " + status + " from trellis");
                });
    }

    /** Tells trellis whether the grove's acorn daemon is connected here. */
    public void reportAcorn(UUID groveId, boolean connected) {
        restClient.put()
                .uri("/api/gateway/groves/{id}/agent/connection", groveId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("connected", connected))
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    // 404: the grove is gone, so there is nothing left to tell.
                    if (status == 204 || status == 404) {
                        return null;
                    }
                    throw new IllegalStateException("Unexpected status " + status + " from trellis");
                });
    }

    public List<GatewayKey> listKeys(UUID cultivatorId) {
        return restClient.get()
                .uri("/api/gateway/cultivators/{id}/keys", cultivatorId)
                .retrieve()
                .body(new ParameterizedTypeReference<List<GatewayKey>>() {});
    }
}
