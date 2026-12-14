package dev.orchard.fence.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("standalone")
@AutoConfigureMockMvc
class StandaloneAuthTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RegisteredClientRepository registeredClientRepository;

    @Test
    void trowelCliIsRegistered() {
        assertThat(registeredClientRepository.findByClientId("trowel-cli")).isNotNull();
    }

    @Test
    void authorizationCodeSignInSucceedsOnTheFirstExchange() throws Exception {
        MockHttpSession session = new MockHttpSession();
        String verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        String redirectUri = "http://localhost:3000/callback";

        URI authorizeUri = UriComponentsBuilder.fromPath("/oauth2/authorize")
                .queryParam("response_type", "code")
                .queryParam("client_id", "orchard-ui")
                .queryParam("redirect_uri", redirectUri)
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

        MvcResult token = mockMvc.perform(post("/oauth2/token")
                        .session(session)
                        .contentType("application/x-www-form-urlencoded")
                        .param("grant_type", "authorization_code")
                        .param("code", code)
                        .param("redirect_uri", redirectUri)
                        .param("client_id", "orchard-ui")
                        .param("code_verifier", verifier))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id_token").exists())
                .andReturn();
        String idToken = com.jayway.jsonpath.JsonPath.read(token.getResponse().getContentAsString(), "$.id_token");
        String payload = new String(Base64.getUrlDecoder().decode(idToken.split("\\.")[1]), StandardCharsets.UTF_8);
        assertThat((Object) com.jayway.jsonpath.JsonPath.read(payload, "$.auth_time")).isNotNull();
    }

    @Test
    void deviceVerificationSucceedsWithoutPriorAuthentication() throws Exception {
        MvcResult deviceAuthResult = mockMvc.perform(post("/oauth2/device_authorization")
                        .contentType("application/x-www-form-urlencoded")
                        .param("client_id", "trowel-cli"))
                .andExpect(status().isOk())
                .andReturn();
        String responseContent = deviceAuthResult.getResponse().getContentAsString();
        String deviceCode = com.jayway.jsonpath.JsonPath.read(responseContent, "$.device_code");
        String userCode = com.jayway.jsonpath.JsonPath.read(responseContent, "$.user_code");
        assertThat(deviceCode).isNotBlank();
        assertThat(userCode).isNotBlank();

        mockMvc.perform(post("/oauth2/device_verification")
                        .param("user_code", userCode))
                .andExpect(status().is3xxRedirection());

        mockMvc.perform(post("/oauth2/token")
                        .contentType("application/x-www-form-urlencoded")
                        .param("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                        .param("device_code", deviceCode)
                        .param("client_id", "trowel-cli"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.access_token").exists());
    }
}
