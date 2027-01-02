package org.orchard.gateway.acorn;

import org.orchard.gateway.api.TrellisApiClient;
import org.orchard.gateway.auth.FenceTokenClient;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.NO_CONTENT;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class FenceAgentVerifyClientTest {

    private MockRestServiceServer server;
    private FenceAgentVerifyClient client;

    private void setUp(String baseUrl) {
        FenceTokenClient tokenClient = mock(FenceTokenClient.class);
        when(tokenClient.accessToken()).thenReturn("gateway-token");
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new FenceAgentVerifyClient(TrellisApiClient.buildRestClient(builder, baseUrl, tokenClient));
    }

    @Test
    void verify_postsGroveAndSecretWithTheGatewayToken_and204IsValid() {
        setUp("http://fence:7779");
        UUID groveId = UUID.randomUUID();
        server.expect(requestTo("http://fence:7779/acorn/verify"))
                .andExpect(method(POST))
                .andExpect(header("Authorization", "Bearer gateway-token"))
                .andExpect(content().json("{\"groveId\":\"" + groveId + "\",\"secret\":\"s3cret\"}"))
                .andRespond(withStatus(NO_CONTENT));

        assertThat(client.verify(groveId, "s3cret")).isTrue();
        server.verify();
    }

    @Test
    void verify_401IsInvalid() {
        setUp("http://fence:7779");
        server.expect(requestTo("http://fence:7779/acorn/verify"))
                .andRespond(withStatus(UNAUTHORIZED));

        assertThat(client.verify(UUID.randomUUID(), "wrong")).isFalse();
        server.verify();
    }

    /** Fence's resource server challenges a token it will not take; the verify endpoint itself never does. */
    @Test
    void verify_rejectedGatewayTokenIsNotABadSecret() {
        setUp("http://fence:7779");
        server.expect(requestTo("http://fence:7779/acorn/verify"))
                .andRespond(withStatus(UNAUTHORIZED).header("WWW-Authenticate", "Bearer error=\"invalid_token\""));

        assertThatThrownBy(() -> client.verify(UUID.randomUUID(), "s3cret"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway token");
        server.verify();
    }

    @Test
    void verify_gatewayTokenWithoutTheScopeIsRejectedToo() {
        setUp("http://fence:7779");
        server.expect(requestTo("http://fence:7779/acorn/verify"))
                .andRespond(withStatus(FORBIDDEN));

        assertThatThrownBy(() -> client.verify(UUID.randomUUID(), "s3cret"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway token");
        server.verify();
    }

    @Test
    void verify_otherStatusesThrow_neverGuessed() {
        setUp("http://fence:7779");
        server.expect(requestTo("http://fence:7779/acorn/verify"))
                .andRespond(withStatus(INTERNAL_SERVER_ERROR));

        assertThatThrownBy(() -> client.verify(UUID.randomUUID(), "s3cret"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("500");
        server.verify();
    }

    @Test
    void verify_unreachableFenceThrows() {
        // No mock server bound: a real connection to a dead port must surface as an exception.
        FenceTokenClient tokenClient = mock(FenceTokenClient.class);
        when(tokenClient.accessToken()).thenReturn("gateway-token");
        RestClient restClient = TrellisApiClient.buildRestClient("http://localhost:1", tokenClient);
        FenceAgentVerifyClient unreachable = new FenceAgentVerifyClient(restClient);

        assertThatThrownBy(() -> unreachable.verify(UUID.randomUUID(), "s3cret"))
                .isInstanceOf(RuntimeException.class);
    }
}
