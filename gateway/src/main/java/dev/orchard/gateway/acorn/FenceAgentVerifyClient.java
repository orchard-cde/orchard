package dev.orchard.gateway.acorn;

import org.springframework.http.HttpHeaders;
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

    /** Fence refused the gateway's own token, so it never looked at the grove's secret. */
    public static final class GatewayTokenRejected extends IllegalStateException {
        GatewayTokenRejected(int status) {
            super("fence rejected the gateway token (" + status + ")");
        }
    }

    private final RestClient restClient;

    public FenceAgentVerifyClient(RestClient restClient) {
        this.restClient = restClient;
    }

    /**
     * 204 from fence means the secret is the grove's current one; 401 means it
     * is not. Anything else — including fence being unreachable — throws, so
     * "could not ask" is never mistaken for a valid secret.
     *
     * @throws GatewayTokenRejected if fence refused the gateway's token: a 403, or a 401
     *         carrying the bearer challenge, which fence's answer about a secret never does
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
                    if (status == 403
                            || status == 401 && response.getHeaders().containsHeader(HttpHeaders.WWW_AUTHENTICATE)) {
                        throw new GatewayTokenRejected(status);
                    }
                    if (status == 401) {
                        return false;
                    }
                    throw new IllegalStateException("Unexpected status " + status + " from fence");
                });
    }
}
