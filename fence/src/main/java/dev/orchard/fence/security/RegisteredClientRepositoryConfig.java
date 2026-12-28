package dev.orchard.fence.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;

import org.springframework.util.StringUtils;

import java.util.UUID;

@Configuration
public class RegisteredClientRepositoryConfig {

    @Bean
    RegisteredClientRepository registeredClientRepository(
            FenceClientProperties clientProperties,
            FenceGatewayClientProperties gatewayClientProperties,
            FenceTrellisClientProperties trellisClientProperties) {

        // trowel-cli is always public: a CLI can't safely hold a secret. orchard-ui is
        // confidential when a client secret is configured and public when it is blank.
        RegisteredClient trowelCli = RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId("trowel-cli")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .scope("openid")
                .clientSettings(ClientSettings.builder()
                        .requireAuthorizationConsent(false)
                        .build())
                .tokenSettings(rotatingRefreshTokens())
                .build();

        boolean confidential = StringUtils.hasText(clientProperties.getClientSecret());
        RegisteredClient.Builder orchardUiBuilder = RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId(clientProperties.getClientId())
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .redirectUri(clientProperties.getRedirectUri())
                .postLogoutRedirectUri(clientProperties.getPostLogoutRedirectUri())
                .scope("openid")
                .scope("profile")
                .scope("email")
                .clientSettings(ClientSettings.builder()
                        .requireAuthorizationConsent(false)
                        .requireProofKey(true)
                        .build());
        if (confidential) {
            orchardUiBuilder
                    .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                    .clientSecret("{noop}" + clientProperties.getClientSecret());
        } else {
            orchardUiBuilder
                    .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                    .tokenSettings(rotatingRefreshTokens());
        }
        RegisteredClient orchardUi = orchardUiBuilder.build();

        // Confidential client: the SSH gateway authenticates with client_id +
        // client_secret (CLIENT_SECRET_BASIC) to mint its own client_credentials
        // service token for trellis /api/gateway/** calls. The secret must equal
        // the gateway's own GATEWAY_OAUTH2_CLIENT_SECRET in deployment.
        RegisteredClient orchardGateway = RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId(gatewayClientProperties.getClientId())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .clientSecret("{noop}" + gatewayClientProperties.getClientSecret())
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .scope("openid")
                .scope("gateway")
                .clientSettings(ClientSettings.builder()
                        .requireAuthorizationConsent(false)
                        .build())
                .build();

        // Trellis authenticates as its own client_credentials client to issue and
        // revoke per-grove acorn secrets. Only it has SCOPE_acorn.
        RegisteredClient orchardTrellis = RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId(trellisClientProperties.getClientId())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .clientSecret("{noop}" + trellisClientProperties.getClientSecret())
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .scope("acorn")
                .clientSettings(ClientSettings.builder()
                        .requireAuthorizationConsent(false)
                        .build())
                .build();

        return new InMemoryRegisteredClientRepository(trowelCli, orchardUi, orchardGateway, orchardTrellis);
    }

    private static TokenSettings rotatingRefreshTokens() {
        return TokenSettings.builder().reuseRefreshTokens(false).build();
    }
}
