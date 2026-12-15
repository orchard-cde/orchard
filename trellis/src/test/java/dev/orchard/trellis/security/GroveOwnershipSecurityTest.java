package dev.orchard.trellis.security;

import com.jayway.jsonpath.JsonPath;
import dev.orchard.api.controller.GroveSseRegistry;
import dev.orchard.core.model.Bee;
import dev.orchard.core.model.BeeSpec;
import dev.orchard.core.model.BeeState;
import dev.orchard.core.model.BeeType;
import dev.orchard.core.model.Grove;
import dev.orchard.core.model.GroveState;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.VmPlot;
import dev.orchard.core.model.VmSpec;
import dev.orchard.roots.entity.BeeEntity;
import dev.orchard.roots.entity.GroveEntity;
import dev.orchard.roots.repository.BeeRepository;
import dev.orchard.roots.repository.GroveRepository;
import dev.orchard.trellis.OrchardApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = OrchardApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("devserver")
class GroveOwnershipSecurityTest {

    private static final String ALICE_EMAIL = "alice@example.test";
    private static final String BOB_EMAIL = "bob@example.test";
    private static final UUID PROVIDER_ID = UUID.fromString("4b7d6e5f-8091-42a3-bcdf-3a4b5c6d7e8f");

    @TempDir
    static Path knotholeHome;

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:orchard-ownership-" + System.nanoTime());
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("orchard.knothole.vault-path", () -> knotholeHome.resolve("vault").toString());
        registry.add("orchard.knothole.master-key-path", () -> knotholeHome.resolve("master.key").toString());
        registry.add("orchard.security.oauth2.enabled", () -> "true");
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> "http://localhost:7779");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private GroveRepository groveRepository;

    @Autowired
    private BeeRepository beeRepository;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Autowired
    private GroveOwnershipInterceptor ownershipInterceptor;

    @Autowired
    private GroveSseRegistry sseRegistry;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    private final RequestPostProcessor alice =
        jwt().jwt(j -> j.subject("alice").claim("email", ALICE_EMAIL));
    private final RequestPostProcessor bob =
        jwt().jwt(j -> j.subject("bob").claim("email", BOB_EMAIL));

    private UUID aliceId;
    private UUID bobId;
    private Grove aliceGrove;
    private Grove bobGrove;
    private Bee aliceBee;
    private Bee bobBee;

    @BeforeEach
    void fixture() throws Exception {
        aliceId = cultivatorId(alice);
        bobId = cultivatorId(bob);
        aliceGrove = persistGrove(aliceId, "alice-grove");
        bobGrove = persistGrove(bobId, "bob-grove");
        aliceBee = persistBee(aliceGrove);
        bobBee = persistBee(bobGrove);
    }

    private UUID cultivatorId(RequestPostProcessor identity) throws Exception {
        String body = mockMvc.perform(get("/api/me").with(identity))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(JsonPath.read(body, "$.id"));
    }

    private Grove persistGrove(UUID owner, String name) {
        Grove planted = Grove.plant(owner, name, "https://example.invalid/r.git", "main");
        VmPlot plot = new VmPlot(UUID.randomUUID(), planted.id(), PROVIDER_ID, "vm-1", PlotState.ROOTED,
            Instant.now(), null, "127.0.0.1", 22, List.of(), VmSpec.small());
        Grove grove = planted.withState(GroveState.FLOURISHING).withPlot(plot);
        groveRepository.save(GroveEntity.fromModel(grove));
        return grove;
    }

    private Bee persistBee(Grove grove) {
        Bee bee = Bee.hatching(grove.id(), BeeSpec.of(BeeType.CLAUDE_CODE)).withState(BeeState.BUZZING);
        beeRepository.save(BeeEntity.fromModel(bee));
        return bee;
    }

    private GroveState stateOf(Grove grove) {
        return groveRepository.findById(grove.id()).orElseThrow().getState();
    }

    @Test
    void currentCultivatorIsResolvedThroughTheRealWiring() throws Exception {
        mockMvc.perform(get("/api/me").with(alice))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.email").value(ALICE_EMAIL))
            .andExpect(jsonPath("$.id").value(aliceId.toString()));
        mockMvc.perform(get("/api/me").with(bob))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.email").value(BOB_EMAIL))
            .andExpect(jsonPath("$.id").value(bobId.toString()));
        mockMvc.perform(get("/api/me"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void anotherCultivatorCannotSeeOrClearTheGrove() throws Exception {
        mockMvc.perform(get("/api/groves/{id}", aliceGrove.id()).with(alice))
            .andExpect(status().isOk());

        mockMvc.perform(get("/api/groves/{id}", aliceGrove.id()).with(bob))
            .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/groves/{id}", aliceGrove.id()).with(bob))
            .andExpect(status().isNotFound());

        assertThat(stateOf(aliceGrove)).isEqualTo(GroveState.FLOURISHING);
        mockMvc.perform(get("/api/groves/{id}", aliceGrove.id()).with(alice))
            .andExpect(status().isOk());
    }

    @Test
    void beesAreReachableOnlyThroughTheirOwnGrove() throws Exception {
        mockMvc.perform(get("/api/groves/{g}/bees/{b}", aliceGrove.id(), aliceBee.id()).with(alice))
            .andExpect(status().isOk());

        mockMvc.perform(get("/api/groves/{g}/bees/{b}", aliceGrove.id(), aliceBee.id()).with(bob))
            .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/groves/{g}/bees/{b}", aliceGrove.id(), bobBee.id()).with(alice))
            .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/groves/{g}/bees/{b}/actions/smoke", aliceGrove.id(), bobBee.id()).with(alice))
            .andExpect(status().isNotFound());

        assertThat(beeRepository.findById(bobBee.id()).orElseThrow().getState()).isEqualTo(BeeState.BUZZING);
    }

    @Test
    void serviceTokenWithoutEmailIsRejected() throws Exception {
        mockMvc.perform(get("/api/groves/{id}", aliceGrove.id())
                .with(jwt().jwt(j -> j.subject("gateway"))))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void paddedGroveIdFromAnotherCultivatorIsRefused() throws Exception {
        when(jwtDecoder.decode("bob-token")).thenReturn(Jwt.withTokenValue("bob-token")
            .header("alg", "none").subject("bob").claim("email", BOB_EMAIL)
            .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build());
        when(jwtDecoder.decode("alice-token")).thenReturn(Jwt.withTokenValue("alice-token")
            .header("alg", "none").subject("alice").claim("email", ALICE_EMAIL)
            .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build());
        HttpClient client = HttpClient.newHttpClient();

        HttpResponse<String> alicePadded = send(client, "GET", "/api/groves/%20" + aliceGrove.id(), "alice-token");
        assertThat(alicePadded.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(alicePadded.body(), "$.id")).isEqualTo(aliceGrove.id().toString());

        assertThat(send(client, "GET", "/api/groves/%20" + aliceGrove.id(), "bob-token").statusCode()).isEqualTo(404);
        assertThat(send(client, "DELETE", "/api/groves/%20" + aliceGrove.id(), "bob-token").statusCode()).isEqualTo(404);
        assertThat(stateOf(aliceGrove)).isEqualTo(GroveState.FLOURISHING);
    }

    @Test
    void everyGroveOrBeeScopedRouteSitsBehindTheOwnershipCheck() throws Exception {
        List<String> exemptPrefixes = List.of("/api/gateway/");
        List<String> checked = new ArrayList<>();
        List<String> unguarded = new ArrayList<>();

        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                boolean scoped = pattern.contains("{groveId}") || pattern.contains("{beeId}");
                if (!scoped || exemptPrefixes.stream().anyMatch(pattern::startsWith)) {
                    continue;
                }
                checked.add(pattern);
                if (!ownershipInterceptorApplies(info, pattern)) {
                    unguarded.add(pattern);
                }
            }
        }

        assertThat(checked).contains("/api/groves/{groveId}", "/api/groves/{groveId}/bees/{beeId}");
        assertThat(unguarded).as("grove- or bee-scoped routes outside the ownership interceptor").isEmpty();
    }

    private boolean ownershipInterceptorApplies(RequestMappingInfo info, String pattern) throws Exception {
        String method = info.getMethodsCondition().getMethods().stream()
            .findFirst().map(Enum::name).orElse("GET");
        MockHttpServletRequest request = new MockHttpServletRequest(method, pattern.replaceAll("\\{[^}]+}", UUID.randomUUID().toString()));
        info.getConsumesCondition().getConsumableMediaTypes().stream().findFirst()
            .ifPresent(type -> request.setContentType(type.toString()));
        info.getProducesCondition().getProducibleMediaTypes().stream().findFirst()
            .ifPresent(type -> request.addHeader("Accept", type.toString()));
        HandlerExecutionChain chain = handlerMapping.getHandler(request);
        assertThat(chain).as("handler resolved for " + pattern).isNotNull();
        return chain.getInterceptorList().contains(ownershipInterceptor);
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, String token) throws Exception {
        return client.send(requestFor(method, path, token, "application/json"), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest requestFor(String method, String path, String token, String accept) {
        return HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .header("Authorization", "Bearer " + token)
            .header("Accept", accept)
            .method(method, HttpRequest.BodyPublishers.noBody())
            .build();
    }

    private void stubToken(String token, String subject, String email) {
        when(jwtDecoder.decode(token)).thenReturn(Jwt.withTokenValue(token)
            .header("alg", "none").subject(subject).claim("email", email)
            .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build());
    }

    @Test
    void textRoutesRefuseANonOwnerWithTheRealAcceptHeaders() throws Exception {
        stubToken("bob-token", "bob", BOB_EMAIL);
        HttpClient client = HttpClient.newHttpClient();

        HttpResponse<String> events = client.send(
            requestFor("GET", "/api/groves/" + aliceGrove.id() + "/events", "bob-token", "text/event-stream"),
            HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> sshConfig = client.send(
            requestFor("GET", "/api/groves/" + aliceGrove.id() + "/ssh-config", "bob-token", "text/plain"),
            HttpResponse.BodyHandlers.ofString());

        assertThat(events.statusCode()).isEqualTo(404);
        assertThat(events.body()).isEmpty();
        assertThat(sshConfig.statusCode()).isEqualTo(404);
        assertThat(sshConfig.body()).isEmpty();
    }

    @Test
    void ownerEventStreamIsAccepted() throws Exception {
        stubToken("alice-token", "alice", ALICE_EMAIL);
        HttpClient client = HttpClient.newHttpClient();

        CompletableFuture<HttpResponse<java.io.InputStream>> pending = client.sendAsync(
            requestFor("GET", "/api/groves/" + aliceGrove.id() + "/events", "alice-token", "text/event-stream"),
            HttpResponse.BodyHandlers.ofInputStream());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!pending.isDone() && System.nanoTime() < deadline) {
            sseRegistry.broadcast(aliceGrove.id(), "probe", Map.of("probe", "headers"));
            Thread.sleep(50);
        }
        HttpResponse<java.io.InputStream> events = pending.get(1, TimeUnit.SECONDS);
        events.body().close();

        assertThat(events.statusCode()).isEqualTo(200);
        assertThat(events.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
    }
}
