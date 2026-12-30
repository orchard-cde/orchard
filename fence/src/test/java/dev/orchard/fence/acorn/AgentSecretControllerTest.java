package dev.orchard.fence.acorn;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "fence.signing-key.path=${java.io.tmpdir}/orchard-agent-secret-test/signing-key.jwk",
        "fence.issuer=http://localhost:7779",
        "fence.client.client-id=orchard-ui",
        "fence.gateway-client.client-id=orchard-gateway",
        "fence.gateway-client.client-secret=test-secret",
        "fence.trellis-client.client-id=orchard-trellis",
        "fence.trellis-client.client-secret=test-trellis-secret"
})
@ActiveProfiles("standalone")
@AutoConfigureMockMvc
class AgentSecretControllerTest {
    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("orchard.fence.agent-secrets-path", () -> tempDir.resolve("acorn-secrets").toString());
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JWKSet jwkSet;

    private String token(String scope) throws JOSEException {
        RSAKey signingKey = (RSAKey) jwkSet.getKeys().get(0);
        long nowSeconds = System.currentTimeMillis() / 1000;
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .subject("service")
                .issuer("http://localhost:7779")
                .audience("orchard-ui")
                .issueTime(new Date(nowSeconds * 1000))
                .expirationTime(new Date((nowSeconds + 3600) * 1000))
                .jwtID(UUID.randomUUID().toString());
        if (scope != null) {
            claims.claim("scope", scope);
        }
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(), claims.build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    private String issue(UUID groveId) throws Exception {
        String body = mockMvc.perform(put("/acorn/groves/{id}/secret", groveId)
                        .header("Authorization", "Bearer " + token("acorn")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.secret").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.read(body, "$.secret");
    }

    private void verify(UUID groveId, String secret, int expectedStatus) throws Exception {
        String body = """
                {"groveId":"%s","secret":"%s"}
                """.formatted(groveId, secret == null ? "" : secret);
        mockMvc.perform(post("/acorn/verify")
                        .header("Authorization", "Bearer " + token("gateway"))
                        .contentType("application/json")
                        .content(body))
                .andExpect(status().is(expectedStatus));
    }

    @Test
    void replacementAndDeletionRevokeTheOldSecret() throws Exception {
        UUID groveId = UUID.randomUUID();
        UUID otherGrove = UUID.randomUUID();
        String first = issue(groveId);
        assertThat(Base64.getUrlDecoder().decode(first)).hasSize(32);

        verify(groveId, first, 204);
        verify(otherGrove, first, 401);

        String second = issue(groveId);
        assertThat(second).isNotEqualTo(first);
        verify(groveId, first, 401);
        verify(groveId, second, 204);

        mockMvc.perform(delete("/acorn/groves/{id}/secret", groveId)
                        .header("Authorization", "Bearer " + token("acorn")))
                .andExpect(status().isNoContent());
        verify(groveId, second, 401);

        // The file contains only the hash, never the plaintext secret.
        String file = Files.readString(tempDir.resolve("acorn-secrets"));
        assertThat(file).doesNotContain(first).doesNotContain(second);
    }

    /** The gateway tells a refused token from a refused secret by the bearer challenge. */
    @Test
    void onlyARejectedTokenIsChallenged() throws Exception {
        String body = """
                {"groveId":"%s","secret":"wrong"}
                """.formatted(UUID.randomUUID());

        mockMvc.perform(post("/acorn/verify")
                        .header("Authorization", "Bearer " + token("gateway"))
                        .contentType("application/json")
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("WWW-Authenticate"));
        mockMvc.perform(post("/acorn/verify")
                        .header("Authorization", "Bearer not-a-token")
                        .contentType("application/json")
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", startsWith("Bearer")));
    }

    @Test
    void scopesAreEnforcedOnEveryEndpoint() throws Exception {
        UUID groveId = UUID.randomUUID();
        String secret = issue(groveId);

        // Gateway scope cannot issue or delete.
        mockMvc.perform(put("/acorn/groves/{id}/secret", groveId)
                        .header("Authorization", "Bearer " + token("gateway")))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/acorn/groves/{id}/secret", groveId)
                        .header("Authorization", "Bearer " + token("gateway")))
                .andExpect(status().isForbidden());

        // Trellis scope cannot verify.
        mockMvc.perform(post("/acorn/verify")
                        .header("Authorization", "Bearer " + token("acorn"))
                        .contentType("application/json")
                        .content("""
                                {"groveId":"%s","secret":"%s"}
                                """.formatted(groveId, secret)))
                .andExpect(status().isForbidden());

        // A user token (no scope) is forbidden everywhere.
        mockMvc.perform(put("/acorn/groves/{id}/secret", groveId)
                        .header("Authorization", "Bearer " + token(null)))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/acorn/groves/{id}/secret", groveId)
                        .header("Authorization", "Bearer " + token(null)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/acorn/verify")
                        .header("Authorization", "Bearer " + token(null))
                        .contentType("application/json")
                        .content("""
                                {"groveId":"%s","secret":"%s"}
                                """.formatted(groveId, secret)))
                .andExpect(status().isForbidden());
    }
}
