package dev.orchard.api.service;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.springframework.http.HttpStatus.NO_CONTENT;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class FenceAgentClientTest {

    private MockRestServiceServer server;
    private FenceAgentClient client;

    private void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://fence:7779");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new FenceAgentClient(builder.build(), new ObjectMapper(), "orchard-trellis", "trellis-secret");
    }

    private void expectTokenFetch() {
        String basic = "Basic " + Base64.getEncoder()
            .encodeToString("orchard-trellis:trellis-secret".getBytes(StandardCharsets.UTF_8));
        server.expect(requestTo("http://fence:7779/oauth2/token"))
            .andExpect(method(org.springframework.http.HttpMethod.POST))
            .andExpect(header("Authorization", basic))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("grant_type=client_credentials")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("scope=acorn")))
            .andRespond(withSuccess("{\"access_token\":\"trellis-token\",\"expires_in\":3600}", APPLICATION_JSON));
    }

    @Test
    void issue_fetchesTokenOnce_andReturnsTheSecret() {
        setUp();
        UUID groveId = UUID.randomUUID();
        expectTokenFetch();
        server.expect(requestTo("http://fence:7779/acorn/groves/" + groveId + "/secret"))
            .andExpect(method(org.springframework.http.HttpMethod.PUT))
            .andExpect(header("Authorization", "Bearer trellis-token"))
            .andRespond(withSuccess("{\"secret\":\"issued-secret\"}", APPLICATION_JSON));
        // Second issue reuses the cached token: no further token expectation is stubbed.
        server.expect(requestTo("http://fence:7779/acorn/groves/" + groveId + "/secret"))
            .andExpect(header("Authorization", "Bearer trellis-token"))
            .andRespond(withSuccess("{\"secret\":\"second-secret\"}", APPLICATION_JSON));

        assertThat(client.issue(groveId)).isEqualTo("issued-secret");
        assertThat(client.issue(groveId)).isEqualTo("second-secret");
        server.verify();
    }

    @Test
    void revoke_deletesWithTheBearerToken() {
        setUp();
        UUID groveId = UUID.randomUUID();
        expectTokenFetch();
        server.expect(requestTo("http://fence:7779/acorn/groves/" + groveId + "/secret"))
            .andExpect(method(org.springframework.http.HttpMethod.DELETE))
            .andExpect(header("Authorization", "Bearer trellis-token"))
            .andRespond(withStatus(NO_CONTENT));

        client.revoke(groveId);
        server.verify();
    }

    @Test
    void issue_non200AfterToken_throwsNamingTheStatus() {
        setUp();
        UUID groveId = UUID.randomUUID();
        expectTokenFetch();
        server.expect(requestTo("http://fence:7779/acorn/groves/" + groveId + "/secret"))
            .andRespond(withStatus(UNAUTHORIZED));

        assertThatThrownBy(() -> client.issue(groveId))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("401");
        server.verify();
    }

    /** Fence URL-decodes Basic credentials (RFC 6749 §2.3.1), so reserved characters must be encoded. */
    @Test
    void credentialsAreFormEncodedBeforeBasic() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://fence:7779");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new FenceAgentClient(builder.build(), new ObjectMapper(), "orchard-trellis", "a+b%c");
        server.expect(requestTo("http://fence:7779/oauth2/token"))
            .andExpect(header("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString("orchard-trellis:a%2Bb%25c".getBytes(StandardCharsets.UTF_8))))
            .andRespond(withSuccess("{\"access_token\":\"t\"}", APPLICATION_JSON));
        server.expect(method(org.springframework.http.HttpMethod.DELETE)).andRespond(withStatus(NO_CONTENT));

        client.revoke(UUID.randomUUID());
        server.verify();
    }

    @Test
    void aFenceThatNeverAnswersTimesOut() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            AcornProperties properties = new AcornProperties();
            properties.getFence().setBaseUrl("http://" + silent.getInetAddress().getHostAddress()
                + ":" + silent.getLocalPort());
            properties.getFence().setClientSecret("s");
            properties.getFence().setReadTimeout(Duration.ofMillis(200));
            FenceAgentClient hung = new FenceAgentClient(properties, RestClient.builder(), new ObjectMapper());

            assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                assertThatThrownBy(() -> hung.revoke(UUID.randomUUID()))
                    .isInstanceOf(ResourceAccessException.class));
        }
    }
}
