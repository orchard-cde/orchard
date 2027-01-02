package org.orchard.gateway.config;

import org.orchard.gateway.acorn.FenceAgentVerifyClient;
import org.orchard.gateway.api.TrellisApiClient;
import org.orchard.gateway.auth.FenceTokenClient;
import org.orchard.gateway.server.HostKeyProvider;
import org.apache.sshd.client.SshClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

@Configuration
public class HttpClientConfig {

    @Bean(destroyMethod = "stop")
    SshClient sshClient() {
        return SshClient.setUpDefaultClient();
    }

    @Bean
    HostKeyProvider hostKeyProvider(GatewayProperties properties) {
        return new HostKeyProvider(properties.getHostKeyPath());
    }

    @Bean
    FenceTokenClient fenceTokenClient(RestClient.Builder builder, GatewayProperties properties) {
        return new FenceTokenClient(builder.requestFactory(TrellisApiClient.requestFactory()).build(), properties);
    }

    @Bean
    RestClient trellisRestClient(GatewayProperties properties, FenceTokenClient fenceTokenClient) {
        return TrellisApiClient.buildRestClient(properties.getTrellis().getBaseUrl(), fenceTokenClient);
    }

    @Bean
    TrellisApiClient trellisApiClient(RestClient trellisRestClient, ObjectMapper objectMapper) {
        return new TrellisApiClient(trellisRestClient, objectMapper);
    }

    @Bean
    FenceAgentVerifyClient fenceAgentVerifyClient(GatewayProperties properties, FenceTokenClient fenceTokenClient) {
        RestClient fenceRestClient = TrellisApiClient.buildRestClient(properties.getFence().getIssuerUri(), fenceTokenClient);
        return new FenceAgentVerifyClient(fenceRestClient);
    }
}
