package dev.orchard.api.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/**
 * Trellis's client for fence's per-grove acorn secret endpoints. Authenticates with trellis's
 * own client_credentials token (SCOPE_acorn, cached until shortly before expiry) and calls
 * {@code PUT}/{@code DELETE /acorn/groves/{groveId}/secret}. Secrets travel only in request
 * and response bodies — never in logs, URLs or exception messages beyond the HTTP status.
 */
@Component
@RegisterReflectionForBinding(FenceAgentClient.TokenResponse.class)
public final class FenceAgentClient {

    @JsonIgnoreProperties(ignoreUnknown = true)
    record TokenResponse(
            @JsonProperty("access_token") String accessToken,
            @JsonProperty("expires_in") Long expiresIn) {}

    record SecretResponse(String secret) {}

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String clientId;
    private final String clientSecret;

    private volatile String accessToken;
    private volatile Instant expiresAt = Instant.EPOCH;

    @Autowired
    public FenceAgentClient(AcornProperties properties, RestClient.Builder builder, ObjectMapper objectMapper) {
        this(builder.baseUrl(properties.getFence().getBaseUrl())
                .requestFactory(requestFactory(properties.getFence())).build(), objectMapper,
            properties.getFence().getClientId(), properties.getFence().getClientSecret());
    }

    /** Bounded, so a hung fence cannot stall planting or clearing. */
    private static JdkClientHttpRequestFactory requestFactory(AcornProperties.Fence fence) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(fence.getConnectTimeout()).build());
        factory.setReadTimeout(fence.getReadTimeout());
        return factory;
    }

    FenceAgentClient(RestClient restClient, ObjectMapper objectMapper, String clientId, String clientSecret) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    /** Asks fence for a fresh secret for the grove, replacing any previous one. */
    public String issue(UUID groveId) {
        return restClient.put()
            .uri("/acorn/groves/{groveId}/secret", groveId)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken())
            .exchange((request, response) -> {
                int status = response.getStatusCode().value();
                if (status == 200) {
                    SecretResponse body = objectMapper.readValue(response.getBody(), SecretResponse.class);
                    if (body == null || body.secret() == null || body.secret().isBlank()) {
                        throw new IllegalStateException("fence issued no secret for grove " + groveId);
                    }
                    return body.secret();
                }
                throw new IllegalStateException("fence secret issue for grove " + groveId + " returned " + status);
            });
    }

    /** Deletes the grove's secret in fence, so its daemon can no longer connect. */
    public void revoke(UUID groveId) {
        restClient.delete()
            .uri("/acorn/groves/{groveId}/secret", groveId)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken())
            .exchange((request, response) -> {
                int status = response.getStatusCode().value();
                if (status != 204) {
                    throw new IllegalStateException("fence secret revoke for grove " + groveId + " returned " + status);
                }
                return null;
            });
    }

    private synchronized String accessToken() {
        if (accessToken != null && expiresAt.isAfter(Instant.now().plusSeconds(30))) {
            return accessToken;
        }
        // RFC 6749 §2.3.1: both are form-encoded first, and fence decodes them.
        String basic = Base64.getEncoder().encodeToString(
            (URLEncoder.encode(clientId, StandardCharsets.UTF_8) + ":"
                + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("scope", "acorn");

        TokenResponse body = restClient.post()
            .uri("/oauth2/token")
            .header(HttpHeaders.AUTHORIZATION, "Basic " + basic)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(form)
            .retrieve()
            .body(TokenResponse.class);

        if (body == null || body.accessToken() == null) {
            throw new IllegalStateException("fence token response has no access_token");
        }
        accessToken = body.accessToken();
        long expiresIn = body.expiresIn() != null ? body.expiresIn() : 3600;
        expiresAt = Instant.now().plusSeconds(expiresIn);
        return accessToken;
    }
}
