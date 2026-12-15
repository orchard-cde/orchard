package dev.orchard.fence.security;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OrchardUiClientTest {

    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String REDIRECT_URI = "http://localhost:3000/callback";

    abstract static class Base {

        @Autowired
        MockMvc mockMvc;

        String authorizationCode() throws Exception {
            MockHttpSession session = new MockHttpSession();
            String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(VERIFIER.getBytes(StandardCharsets.US_ASCII)));
            URI authorizeUri = UriComponentsBuilder.fromPath("/oauth2/authorize")
                    .queryParam("response_type", "code")
                    .queryParam("client_id", "orchard-ui")
                    .queryParam("redirect_uri", REDIRECT_URI)
                    .queryParam("scope", "openid profile email")
                    .queryParam("state", "s")
                    .queryParam("code_challenge", challenge)
                    .queryParam("code_challenge_method", "S256")
                    .build().encode().toUri();
            MvcResult authorize = mockMvc.perform(get(authorizeUri).session(session))
                    .andExpect(status().is3xxRedirection())
                    .andReturn();
            String code = UriComponentsBuilder.fromUriString(authorize.getResponse().getRedirectedUrl())
                    .build().getQueryParams().getFirst("code");
            assertThat(code).isNotBlank();
            return code;
        }
    }

    @Nested
    @SpringBootTest(properties = "fence.client.client-secret=s3cret")
    @ActiveProfiles("standalone")
    @AutoConfigureMockMvc
    class Confidential extends Base {

        @Test
        void confidentialUiGetsARefreshTokenThatWorksTwice() throws Exception {
            MvcResult token = mockMvc.perform(post("/oauth2/token")
                            .header("Authorization", basic("orchard-ui", "s3cret"))
                            .contentType("application/x-www-form-urlencoded")
                            .param("grant_type", "authorization_code")
                            .param("code", authorizationCode())
                            .param("redirect_uri", REDIRECT_URI)
                            .param("code_verifier", VERIFIER))
                    .andExpect(status().isOk())
                    .andReturn();
            String refreshToken = JsonPath.read(token.getResponse().getContentAsString(), "$.refresh_token");

            for (int i = 0; i < 2; i++) {
                mockMvc.perform(post("/oauth2/token")
                                .header("Authorization", basic("orchard-ui", "s3cret"))
                                .contentType("application/x-www-form-urlencoded")
                                .param("grant_type", "refresh_token")
                                .param("refresh_token", refreshToken))
                        .andExpect(status().isOk());
            }
        }

        @Test
        void tokenRequestWithoutTheSecretIsRejected() throws Exception {
            mockMvc.perform(post("/oauth2/token")
                            .contentType("application/x-www-form-urlencoded")
                            .param("grant_type", "authorization_code")
                            .param("code", authorizationCode())
                            .param("redirect_uri", REDIRECT_URI)
                            .param("client_id", "orchard-ui")
                            .param("code_verifier", VERIFIER))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Nested
    @SpringBootTest(properties = "fence.client.client-secret=s3cret")
    @ActiveProfiles("standalone")
    @AutoConfigureMockMvc
    class ConfidentialRefresh extends Base {

        @Test
        void refreshWithoutTheSecretIsRejected() throws Exception {
            MvcResult token = mockMvc.perform(post("/oauth2/token")
                            .header("Authorization", basic("orchard-ui", "s3cret"))
                            .contentType("application/x-www-form-urlencoded")
                            .param("grant_type", "authorization_code")
                            .param("code", authorizationCode())
                            .param("redirect_uri", REDIRECT_URI)
                            .param("code_verifier", VERIFIER))
                    .andExpect(status().isOk())
                    .andReturn();
            String refreshToken = JsonPath.read(token.getResponse().getContentAsString(), "$.refresh_token");

            mockMvc.perform(post("/oauth2/token")
                            .contentType("application/x-www-form-urlencoded")
                            .param("grant_type", "refresh_token")
                            .param("refresh_token", refreshToken)
                            .param("client_id", "orchard-ui"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error").value("invalid_client"));
        }
    }

    @Nested
    @SpringBootTest(properties = "fence.client.client-secret=")
    @ActiveProfiles("standalone")
    @AutoConfigureMockMvc
    class Public extends Base {

        @Test
        void publicUiRefreshTokenBehaviourIsPinned() throws Exception {
            mockMvc.perform(post("/oauth2/token")
                            .contentType("application/x-www-form-urlencoded")
                            .param("grant_type", "authorization_code")
                            .param("code", authorizationCode())
                            .param("redirect_uri", REDIRECT_URI)
                            .param("client_id", "orchard-ui")
                            .param("code_verifier", VERIFIER))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.refresh_token").doesNotExist())
                    .andExpect(jsonPath("$.expires_in", allOf(greaterThan(290), lessThanOrEqualTo(300))));
        }
    }

    private static String basic(String id, String secret) {
        return "Basic " + Base64.getEncoder().encodeToString((id + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }
}
