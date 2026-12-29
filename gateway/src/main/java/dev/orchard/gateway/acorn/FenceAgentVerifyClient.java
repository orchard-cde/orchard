package dev.orchard.gateway.acorn;

import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.UUID;

/**
 * Asks fence whether a grove's acorn secret is valid. Authenticates with the
 * gateway's client_credentials token (SCOPE_gateway), injected by the bearer
 * interceptor of the supplied {@link RestClient} — build one with
 * {@link dev.orchard.gateway.api.TrellisApiClient#buildRestClient} against the
 * fence issuer URI. Wired as a bean in {@code HttpClientConfig}.
 */
public final class FenceAgentVerifyClient {

    private final RestClient restClient;

    public FenceAgentVerifyClient(RestClient restClient) {
        this.restClient = restClient;
    }

    /**
     * 204 from fence means the secret is the grove's current one; 401 means it
     * is not. Anything else — including fence being unreachable — throws, so
     * "could not ask" is never mistaken for a valid secret.
     */
    public boolean verify(UUID groveId, String secret) {
        return restClient.post()
                .uri("/acorn/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("groveId", groveId.toString(), "secret", secret))
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    if (status == 204) {
                        return true;
                    }
                    if (status == 401) {
                        return false;
                    }
                    throw new IllegalStateException("Unexpected status " + status + " from fence");
                });
    }
}
