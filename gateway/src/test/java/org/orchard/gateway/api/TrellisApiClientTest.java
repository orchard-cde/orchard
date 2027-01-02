package org.orchard.gateway.api;

import org.orchard.core.model.RouteConnectionDetails.Vm;
import org.orchard.core.model.RouteConnectionDetails.Container;
import org.orchard.core.model.ContainerRuntime;
import org.orchard.core.model.GatewayRoute;
import org.orchard.core.model.RouteConnectionDetails.Pod;
import org.orchard.gateway.auth.FenceTokenClient;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TrellisApiClientTest {

    private FenceTokenClient tokenClient;
    private TrellisApiClient client;
    private MockRestServiceServer server;

    void setUp(String baseUrl) {
        tokenClient = mock(FenceTokenClient.class);
        when(tokenClient.accessToken()).thenReturn("svc-token");
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = TrellisApiClient.buildRestClient(builder, baseUrl, tokenClient);
        client = new TrellisApiClient(restClient, new tools.jackson.databind.ObjectMapper());
    }

    @Test
    void resolveGrove_returnsRoute() {
        setUp("http://trellis:8080");
        UUID groveId = UUID.randomUUID();
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId))
                .andExpect(method(GET))
                .andExpect(header("Authorization", "Bearer svc-token"))
                .andRespond(withSuccess(
                        "{\"groveId\":\"" + groveId + "\",\"cultivatorId\":\"%s\",\"details\":{\"kind\":\"vm\",\"host\":\"127.0.0.1\",\"sshPort\":22},\"state\":\"FLOURISHING\"}"
                                .formatted(UUID.randomUUID()),
                        APPLICATION_JSON));

        Optional<GatewayRoute> route = client.resolveGrove(groveId);
        assertThat(route).isPresent();
        assertThat(route.get().groveId()).isEqualTo(groveId);
        assertThat(route.get().details()).isEqualTo(new Vm("127.0.0.1", 22));
    }

    @Test
    void resolveGrove_unknownAndNotReadyAreEmpty() {
        setUp("http://trellis:8080");
        UUID groveId = UUID.randomUUID();
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId))
                .andRespond(withStatus(NOT_FOUND));
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId))
                .andRespond(withStatus(CONFLICT));

        assertThat(client.resolveGrove(groveId)).isEmpty();
        assertThat(client.resolveGrove(groveId)).isEmpty();
        server.verify();
    }

    @Test
    void authorizeOwner_returnsRouteForOwner() {
        setUp("http://trellis:8080");
        UUID groveId = UUID.randomUUID();
        GatewayRoute expected = new GatewayRoute(groveId, UUID.randomUUID(), "FLOURISHING", new Vm("127.0.0.1", 22));
        server.expect(requestTo("http://trellis:8080/api/gateway/authorize-owner"))
                .andExpect(method(POST))
                .andExpect(content().json("{\"groveId\":\"" + groveId + "\",\"email\":\"alice@example.com\"}"))
                .andRespond(withSuccess(
                        """
                        {"groveId":"%s","cultivatorId":"%s","state":"FLOURISHING",
                         "details":{"kind":"vm","host":"127.0.0.1","sshPort":22}}
                        """.formatted(groveId, expected.cultivatorId()),
                        APPLICATION_JSON));

        assertThat(client.authorizeOwner(groveId, "alice@example.com")).contains(expected);
    }

    @Test
    void authorizeOwner_notOwnerOrUnknown_returnsEmpty() {
        setUp("http://trellis:8080");
        server.expect(requestTo("http://trellis:8080/api/gateway/authorize-owner"))
                .andExpect(method(POST))
                .andRespond(withStatus(FORBIDDEN));

        assertThat(client.authorizeOwner(UUID.randomUUID(), "bob@example.com")).isEmpty();
    }

    @Test
    void resolveGrove_vmRoute() {
        setUp("http://trellis:8080");
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId))
                .andRespond(withSuccess("""
                        {"groveId":"%s","cultivatorId":"%s","state":"FLOURISHING",
                         "details":{"kind":"vm","host":"10.0.5.9","sshPort":2222}}
                        """.formatted(groveId, cultivatorId), APPLICATION_JSON));

        assertThat(client.resolveGrove(groveId)).contains(new GatewayRoute(groveId, cultivatorId, "FLOURISHING", new Vm("10.0.5.9", 2222)));
    }

    @Test
    void resolveGrove_containerRoute() {
        setUp("http://trellis:8080");
        UUID groveId = UUID.randomUUID();
        UUID cultivatorId = UUID.randomUUID();
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId))
                .andRespond(withSuccess("""
                        {"groveId":"%s","cultivatorId":"%s","state":"FLOURISHING",
                         "details":{"kind":"container","runtime":"PODMAN","containerId":"c0ffee",
                         "user":"vscode","workspaceFolder":"/workspaces/app",
                         "engineUrl":"unix:///run/podman/podman.sock"}}
                        """.formatted(groveId, cultivatorId), APPLICATION_JSON));

        GatewayRoute route = client.resolveGrove(groveId).orElseThrow();
        assertThat(route).isEqualTo(new GatewayRoute(groveId, cultivatorId, "FLOURISHING", new Container(ContainerRuntime.PODMAN, "c0ffee", "vscode", "/workspaces/app", "unix:///run/podman/podman.sock")));
    }

    @Test
    void resolveGrove_podRoute_namesThePod() {
        setUp("http://trellis:8080");
        UUID groveId = UUID.randomUUID();
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId))
                .andRespond(withSuccess("""
                        {"groveId":"%s","cultivatorId":"%s","state":"FLOURISHING",
                         "details":{"kind":"pod","namespace":"groves","podName":"grove-1",
                         "user":"vscode","workspaceFolder":"/workspaces/p"}}
                        """.formatted(groveId, UUID.randomUUID()), APPLICATION_JSON));

        GatewayRoute route = client.resolveGrove(groveId).orElseThrow();

        assertThat(route.details()).isEqualTo(
                new Pod("groves", "grove-1", "vscode", "/workspaces/p"));
        assertThat(((Pod) route.details()).containerId()).isEqualTo("groves/grove-1");
    }

    @Test
    void route_ignoresUnknownFieldsEvenWhenTheMapperFailsOnThem() {
        JsonMapper strict = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

        GatewayRoute route = strict.readValue("""
                {"groveId":"%s","cultivatorId":"%s","state":"FLOURISHING","addedByAFutureTrellis":{"x":1},
                 "details":{"kind":"vm","host":"10.0.5.9","sshPort":22,"alsoAdded":true}}
                """.formatted(UUID.randomUUID(), UUID.randomUUID()), GatewayRoute.class);

        assertThat(route.details()).isEqualTo(new Vm("10.0.5.9", 22));
    }

    @Test
    void route_needsOnlyTheFieldsOfItsOwnKind() {
        GatewayRoute vm = new JsonMapper().readValue("""
                {"groveId":"%s","cultivatorId":"%s","state":"FLOURISHING",
                 "details":{"kind":"vm","host":"10.0.5.9","sshPort":22}}
                """.formatted(UUID.randomUUID(), UUID.randomUUID()), GatewayRoute.class);
        GatewayRoute container = new JsonMapper().readValue("""
                {"groveId":"%s","cultivatorId":"%s","state":"FLOURISHING",
                 "details":{"kind":"container","runtime":"DOCKER","containerId":"c0ffee"}}
                """.formatted(UUID.randomUUID(), UUID.randomUUID()), GatewayRoute.class);

        assertThat(vm.details()).isEqualTo(new Vm("10.0.5.9", 22));
        assertThat(container.details())
                .isEqualTo(new Container(ContainerRuntime.DOCKER, "c0ffee", null, null, null));
    }

    @Test
    void route_withoutAKindFailsToParse() {
        assertThatThrownBy(() -> new JsonMapper().readValue("""
                {"groveId":"%s","details":{"host":"10.0.5.9","sshPort":22}}
                """.formatted(UUID.randomUUID()), GatewayRoute.class))
                .hasMessageContaining("kind");
    }

    @Test
    void route_ofAnUnknownKindFailsToParse() {
        assertThatThrownBy(() -> new JsonMapper().readValue("""
                {"groveId":"%s","details":{"kind":"submarine","host":"10.0.5.9","sshPort":22}}
                """.formatted(UUID.randomUUID()), GatewayRoute.class))
                .hasMessageContaining("submarine");
    }

    @Test
    void agentStatus_maps204_403_404() {
        setUp("http://trellis:8080");
        UUID groveId = UUID.randomUUID();
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId + "/agent"))
                .andExpect(method(GET))
                .andExpect(header("Authorization", "Bearer svc-token"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NO_CONTENT));
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId + "/agent"))
                .andRespond(withStatus(FORBIDDEN));
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId + "/agent"))
                .andRespond(withStatus(NOT_FOUND));

        assertThat(client.agentStatus(groveId)).isEqualTo(TrellisApiClient.AgentStatus.ALLOWED);
        assertThat(client.agentStatus(groveId)).isEqualTo(TrellisApiClient.AgentStatus.CLEARED);
        assertThat(client.agentStatus(groveId)).isEqualTo(TrellisApiClient.AgentStatus.UNKNOWN);
        server.verify();
    }

    @Test
    void agentStatus_unexpectedStatusThrows() {
        setUp("http://trellis:8080");
        UUID groveId = UUID.randomUUID();
        server.expect(requestTo("http://trellis:8080/api/gateway/groves/" + groveId + "/agent"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR));

        assertThatThrownBy(() -> client.agentStatus(groveId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("500");
        server.verify();
    }

    @Test
    void listKeys_parsesArray() {
        setUp("http://trellis:8080");
        UUID cultivatorId = UUID.randomUUID();
        server.expect(requestTo("http://trellis:8080/api/gateway/cultivators/" + cultivatorId + "/keys"))
                .andRespond(withSuccess(
                        "[{\"id\":\"%s\",\"name\":\"laptop\",\"publicKey\":\"ssh-ed25519 AAAA test@orchard.dev\",\"fingerprint\":\"SHA256:abc\"}]"
                                .formatted(UUID.randomUUID()),
                        APPLICATION_JSON));

        List<GatewayKey> keys = client.listKeys(cultivatorId);
        assertThat(keys).hasSize(1);
        assertThat(keys.get(0).name()).isEqualTo("laptop");
        assertThat(keys.get(0).fingerprint()).isEqualTo("SHA256:abc");
    }

    @Test
    void reportAcorn_putsTheConnectionState_andThrowsWhenRefused() {
        setUp("http://trellis:8080");
        UUID groveId = UUID.randomUUID();
        String url = "http://trellis:8080/api/gateway/groves/" + groveId + "/agent/connection";
        server.expect(requestTo(url))
                .andExpect(method(org.springframework.http.HttpMethod.PUT))
                .andExpect(header("Authorization", "Bearer svc-token"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers
                        .content().json("{\"connected\":true}"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NO_CONTENT));
        server.expect(requestTo(url))
                .andRespond(withStatus(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR));

        client.reportAcorn(groveId, true);
        assertThatThrownBy(() -> client.reportAcorn(groveId, false)).hasMessageContaining("500");
        server.verify();
    }
}
