package org.orchard.gateway.config;

import org.orchard.gateway.auth.FenceTokenClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.net.ServerSocket;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpClientConfigTest {

    /** The bearer token is fetched on the same thread, before every request. */
    @Test
    @Timeout(30)
    void aTokenEndpointThatNeverAnswersTimesOut() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            GatewayProperties properties = new GatewayProperties();
            properties.getFence().setIssuerUri("http://localhost:" + silent.getLocalPort());
            FenceTokenClient tokens = new HttpClientConfig().fenceTokenClient(RestClient.builder(), properties);

            assertThatThrownBy(tokens::accessToken).isInstanceOf(RuntimeException.class);
        }
    }
}
