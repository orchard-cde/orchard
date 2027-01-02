package org.orchard.fence.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Client-credentials endpoints for acorn secret issue/revoke (trellis,
 * SCOPE_acorn) and verification (gateway, SCOPE_gateway). Ordered ahead of the
 * authorization server and default chains so the StandaloneAuthenticationFilter
 * never replaces the JWT authentication on these endpoints.
 */
@Configuration
public class AgentSecretSecurityConfig {

    @Bean
    @Order(0)
    SecurityFilterChain agentSecretSecurityFilterChain(
            HttpSecurity http, JwtDecoder gatewayTokenJwtDecoder) throws Exception {
        http
                .securityMatchers(matchers -> matchers.requestMatchers("/acorn/**"))
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.POST, "/acorn/verify").hasAuthority("SCOPE_gateway")
                        .requestMatchers(HttpMethod.PUT, "/acorn/groves/*/secret").hasAuthority("SCOPE_acorn")
                        .requestMatchers(HttpMethod.DELETE, "/acorn/groves/*/secret").hasAuthority("SCOPE_acorn")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> jwt.decoder(gatewayTokenJwtDecoder)));

        return http.build();
    }
}
