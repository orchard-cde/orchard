package dev.orchard.api.controller;

import dev.orchard.api.service.BeeService;
import dev.orchard.api.service.GatewayGroveService;
import dev.orchard.api.service.GroveService;
import dev.orchard.api.service.SecretService;
import dev.orchard.core.model.Bee;
import dev.orchard.core.model.BeeSpec;
import dev.orchard.core.model.BeeType;
import dev.orchard.core.model.Grove;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.trellis.config.WebConfig;
import dev.orchard.trellis.security.GroveOwnershipInterceptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({GroveController.class, BeeController.class, GroveEventController.class})
@AutoConfigureMockMvc(addFilters = false)
@Import({GroveController.class, BeeController.class, GroveEventController.class,
    GlobalExceptionHandler.class, WebConfig.class, GroveOwnershipInterceptor.class})
class GroveOwnershipTest {

    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final UUID BEE = UUID.randomUUID();
    private static final Grove GROVE = Grove.plant(OWNER, "g", "https://github.com/test/repo", "main");

    record Route(String name, HttpMethod method, String path, String body) {
        Route(String name, HttpMethod method, String path) {
            this(name, method, path, null);
        }

        MediaType accept() {
            return switch (name) {
                case "events" -> MediaType.TEXT_EVENT_STREAM;
                case "sshConfig" -> MediaType.TEXT_PLAIN;
                default -> MediaType.APPLICATION_JSON;
            };
        }

        @Override
        public String toString() {
            return name;
        }
    }

    static List<Route> routes() {
        return List.of(
            new Route("getGrove", HttpMethod.GET, "/api/groves/{g}"),
            new Route("clearGrove", HttpMethod.DELETE, "/api/groves/{g}"),
            new Route("sshConfig", HttpMethod.GET, "/api/groves/{g}/ssh-config"),
            new Route("stopGrove", HttpMethod.POST, "/api/groves/{g}/actions/stop"),
            new Route("startGrove", HttpMethod.POST, "/api/groves/{g}/actions/start"),
            new Route("createBee", HttpMethod.POST, "/api/groves/{g}/bees", "{\"beeType\":\"OPENCODE\"}"),
            new Route("listBees", HttpMethod.GET, "/api/groves/{g}/bees"),
            new Route("getBee", HttpMethod.GET, "/api/groves/{g}/bees/{b}"),
            new Route("swarmStatus", HttpMethod.GET, "/api/groves/{g}/bees/status"),
            new Route("removeBee", HttpMethod.DELETE, "/api/groves/{g}/bees/{b}"),
            new Route("wakeBee", HttpMethod.POST, "/api/groves/{g}/bees/{b}/actions/wake"),
            new Route("smokeBee", HttpMethod.POST, "/api/groves/{g}/bees/{b}/actions/smoke"),
            new Route("events", HttpMethod.GET, "/api/groves/{g}/events"));
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private GroveService groveService;

    @MockitoBean
    private BeeService beeService;

    @MockitoBean
    private GatewayGroveService gatewayGroveService;

    @MockitoBean
    private SecretService secretService;

    @MockitoBean
    private ProviderInstanceRegistry registry;

    @MockitoBean
    private GroveSseRegistry sseRegistry;

    private MockHttpServletRequestBuilder request(Route route, UUID groveId, UUID caller) {
        MockHttpServletRequestBuilder builder =
            MockMvcRequestBuilders.request(route.method(), route.path(), groveId, BEE).accept(route.accept());
        if (caller != null) {
            builder.requestAttr("cultivatorId", caller);
        }
        if (route.body() != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(route.body());
        }
        return builder;
    }

    private void ownedGrove() {
        when(groveService.getGrove(GROVE.id())).thenReturn(Optional.of(GROVE));
    }

    private void stubControllersToSucceed() {
        Bee bee = Bee.hatching(GROVE.id(), BeeSpec.of(BeeType.OPENCODE));
        when(beeService.attachBee(any(), any(), any())).thenReturn(bee);
        when(beeService.getBee(GROVE.id(), BEE)).thenReturn(Optional.of(bee));
        when(beeService.wake(GROVE.id(), BEE)).thenReturn(Optional.of(bee));
        when(beeService.smoke(GROVE.id(), BEE)).thenReturn(Optional.of(bee));
        when(beeService.removeBee(GROVE.id(), BEE)).thenReturn(true);
        when(groveService.stopGrove(GROVE.id())).thenReturn(Optional.of(GROVE));
        when(groveService.startGrove(GROVE.id())).thenReturn(Optional.of(GROVE));
    }

    private void verifyControllerReached(Route route) {
        switch (route.name()) {
            case "getGrove", "sshConfig" -> verify(groveService, atLeast(2)).getGrove(GROVE.id());
            case "clearGrove" -> verify(groveService).clearGrove(GROVE.id());
            case "stopGrove" -> verify(groveService).stopGrove(GROVE.id());
            case "startGrove" -> verify(groveService).startGrove(GROVE.id());
            case "createBee" -> verify(beeService).attachBee(eq(GROVE.id()), eq(OWNER), any());
            case "listBees", "swarmStatus" -> verify(beeService).listBees(GROVE.id());
            case "getBee" -> verify(beeService).getBee(GROVE.id(), BEE);
            case "removeBee" -> verify(beeService).removeBee(GROVE.id(), BEE);
            case "wakeBee" -> verify(beeService).wake(GROVE.id(), BEE);
            case "smokeBee" -> verify(beeService).smoke(GROVE.id(), BEE);
            case "events" -> verify(sseRegistry).subscribe(GROVE.id());
            default -> throw new AssertionError("unmapped route " + route);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("routes")
    void nonOwner_gets404(Route route) throws Exception {
        ownedGrove();
        stubControllersToSucceed();

        MvcResult result = mockMvc.perform(request(route, GROVE.id(), OTHER))
            .andExpect(status().isNotFound()).andReturn();

        assertThat(result.getResponse().getContentAsString()).isEmpty();
        verify(groveService).getGrove(GROVE.id());
        verifyNoMoreInteractions(groveService, beeService, gatewayGroveService, secretService, registry, sseRegistry);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("routes")
    void unknownGrove_getsTheSame404(Route route) throws Exception {
        ownedGrove();
        stubControllersToSucceed();
        UUID unknown = UUID.randomUUID();

        MvcResult notOwner = mockMvc.perform(request(route, GROVE.id(), OTHER))
            .andExpect(status().isNotFound()).andReturn();
        MvcResult absent = mockMvc.perform(request(route, unknown, OWNER))
            .andExpect(status().isNotFound()).andReturn();

        assertThat(absent.getResponse().getContentAsString()).isEmpty();
        assertThat(notOwner.getResponse().getContentAsString()).isEmpty();
        assertThat(absent.getResponse().getContentType()).isEqualTo(notOwner.getResponse().getContentType());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("routes")
    void noCultivator_gets401(Route route) throws Exception {
        ownedGrove();

        mockMvc.perform(request(route, GROVE.id(), null))
            .andExpect(status().isUnauthorized());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("routes")
    void owner_isNotBlocked(Route route) throws Exception {
        ownedGrove();
        stubControllersToSucceed();

        int status = mockMvc.perform(request(route, GROVE.id(), OWNER)).andReturn().getResponse().getStatus();

        assertThat(status).isNotIn(401, 404);
        verifyControllerReached(route);
    }

    static List<Arguments> paddedRoutes() {
        return routes().stream()
            .flatMap(route -> java.util.stream.Stream.of("%20{id}", "{id}%20", "%09{id}")
                .map(padding -> Arguments.of(route, padding)))
            .toList();
    }

    private MockHttpServletRequestBuilder paddedRequest(Route route, String padding, UUID caller) {
        String paddedId = padding.replace("{id}", GROVE.id().toString());
        String path = route.path().replace("{g}", paddedId).replace("{b}", BEE.toString());
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.request(route.method(), URI.create(path));
        builder.requestAttr("cultivatorId", caller);
        if (route.body() != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(route.body());
        }
        return builder;
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("paddedRoutes")
    void paddedGroveId_fromNonOwner_gets404(Route route, String padding) throws Exception {
        ownedGrove();
        stubControllersToSucceed();

        mockMvc.perform(paddedRequest(route, padding, OTHER))
            .andExpect(status().isNotFound());

        verify(groveService).getGrove(GROVE.id());
        verifyNoMoreInteractions(groveService, beeService, gatewayGroveService, secretService, registry, sseRegistry);
    }

    @Test
    void paddedGroveId_fromOwner_isNotBlocked() throws Exception {
        ownedGrove();
        stubControllersToSucceed();
        Route route = new Route("getBee", HttpMethod.GET, "/api/groves/{g}/bees/{b}");

        mockMvc.perform(paddedRequest(route, "%20{id}", OWNER))
            .andExpect(status().isOk());

        verify(beeService).getBee(GROVE.id(), BEE);
    }

    @Test
    void malformedGroveId_gets400() throws Exception {
        mockMvc.perform(MockMvcRequestBuilders.get("/api/groves/not-a-uuid").requestAttr("cultivatorId", OWNER))
            .andExpect(status().isBadRequest());
    }

    private MockHttpServletRequestBuilder malformedIdRequest(Route route) {
        return MockMvcRequestBuilders
            .request(route.method(), route.path().replace("{g}", "not-a-uuid").replace("{b}", BEE.toString()))
            .accept(route.accept())
            .contentType(MediaType.APPLICATION_JSON).content(route.body() == null ? "" : route.body());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("routes")
    void malformedGroveId_gets400_whateverTheAccept(Route route) throws Exception {
        mockMvc.perform(malformedIdRequest(route).requestAttr("cultivatorId", OWNER))
            .andExpect(status().isBadRequest());

        verifyNoMoreInteractions(groveService, beeService, gatewayGroveService, secretService, registry, sseRegistry);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("routes")
    void malformedGroveId_withoutCultivator_gets401(Route route) throws Exception {
        mockMvc.perform(malformedIdRequest(route))
            .andExpect(status().isUnauthorized());
    }
}
