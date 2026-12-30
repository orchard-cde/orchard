package dev.orchard.api.controller;

import dev.orchard.core.model.RouteConnectionDetails.Pod;
import dev.orchard.core.model.RouteConnectionDetails.Vm;
import dev.orchard.core.model.RouteConnectionDetails.Container;
import dev.orchard.api.dto.GatewayKeyResponse;
import dev.orchard.api.service.GatewayGroveService;
import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.GatewayRoute;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.hasSize;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(GatewayGroveController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import({GatewayGroveController.class, GlobalExceptionHandler.class})
class GatewayGroveControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private GatewayGroveService service;

    @Test
    void resolveGrove_routable_returns200() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.resolveRoute(groveId)).thenReturn(Optional.of(
            new GatewayRoute(groveId, UUID.randomUUID(), "FLOURISHING",
                new Vm("127.0.0.1", 22))));

        mockMvc.perform(get("/api/gateway/groves/{groveId}", groveId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.groveId").value(groveId.toString()))
            .andExpect(jsonPath("$.details.host").value("127.0.0.1"))
            .andExpect(jsonPath("$.details.sshPort").value(22))
            .andExpect(jsonPath("$.state").value("FLOURISHING"))
            .andExpect(jsonPath("$.details.kind").value("vm"));
    }

    @Test
    void resolveGrove_containerRoute_serializesRuntimeAndContainer() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.resolveRoute(groveId)).thenReturn(Optional.of(
            new GatewayRoute(groveId, UUID.randomUUID(), "FLOURISHING",
                new Container(ContainerRuntime.PODMAN, "abc123", "vscode", "/workspaces/demo", "unix:///run/podman/podman.sock"))));

        mockMvc.perform(get("/api/gateway/groves/{groveId}", groveId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.details.kind").value("container"))
            .andExpect(jsonPath("$.details.runtime").value("PODMAN"))
            .andExpect(jsonPath("$.details.containerId").value("abc123"))
            .andExpect(jsonPath("$.details.user").value("vscode"))
            .andExpect(jsonPath("$.details.workspaceFolder").value("/workspaces/demo"))
            .andExpect(jsonPath("$.details.engineUrl").value("unix:///run/podman/podman.sock"));
    }

    @Test
    void resolveGrove_vmAndContainerRoutesCarryOnlyTheirOwnFields() throws Exception {
        UUID groveId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID cultivatorId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        String head = "{\"groveId\":\"11111111-1111-1111-1111-111111111111\","
            + "\"cultivatorId\":\"22222222-2222-2222-2222-222222222222\",\"state\":\"FLOURISHING\",";

        assertWireBytes(new GatewayRoute(groveId, cultivatorId, "FLOURISHING",
                new Vm("127.0.0.1", 22)),
            head + """
                "details":{"kind":"vm","host":"127.0.0.1","sshPort":22}}""");
        assertWireBytes(new GatewayRoute(groveId, cultivatorId, "FLOURISHING",
                new Container(ContainerRuntime.PODMAN, "c0ffee", "vscode", "/workspaces/app", "unix:///run/podman/podman.sock")),
            head + """
                "details":{"kind":"container","runtime":"PODMAN","containerId":"c0ffee",\
                "user":"vscode","workspaceFolder":"/workspaces/app","engineUrl":"unix:///run/podman/podman.sock"}}""");
        assertWireBytes(new GatewayRoute(groveId, cultivatorId, "FLOURISHING",
                new Container(ContainerRuntime.DOCKER, "c0ffee", null, null, null)),
            head + """
                "details":{"kind":"container","runtime":"DOCKER","containerId":"c0ffee",\
                "user":null,"workspaceFolder":null,"engineUrl":null}}""");
    }

    @Test
    void resolveGrove_podRoute() throws Exception {
        UUID groveId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID cultivatorId = UUID.fromString("22222222-2222-2222-2222-222222222222");

        assertWireBytes(new GatewayRoute(groveId, cultivatorId, "FLOURISHING",
                new Pod("groves", "grove-1", "vscode", null)), """
            {"groveId":"11111111-1111-1111-1111-111111111111",\
            "cultivatorId":"22222222-2222-2222-2222-222222222222","state":"FLOURISHING",\
            "details":{"kind":"pod","namespace":"groves","podName":"grove-1","user":"vscode","workspaceFolder":null}}""");
    }

    private void assertWireBytes(GatewayRoute route, String expected) throws Exception {
        when(service.resolveRoute(route.groveId())).thenReturn(Optional.of(route));

        mockMvc.perform(get("/api/gateway/groves/{groveId}", route.groveId()))
            .andExpect(content().string(expected));
    }

    @Test
    void resolveGrove_unknown_returns404() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.resolveRoute(groveId)).thenReturn(Optional.empty());
        when(service.exists(groveId)).thenReturn(false);

        mockMvc.perform(get("/api/gateway/groves/{groveId}", groveId))
            .andExpect(status().isNotFound());
    }

    @Test
    void resolveGrove_notReady_returns409() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.resolveRoute(groveId)).thenReturn(Optional.empty());
        when(service.exists(groveId)).thenReturn(true);

        mockMvc.perform(get("/api/gateway/groves/{groveId}", groveId))
            .andExpect(status().isConflict());
    }

    @Test
    void agentAccess_allowed_returns204() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.agentAccess(groveId)).thenReturn(GatewayGroveService.AgentAccess.ALLOWED);

        mockMvc.perform(get("/api/gateway/groves/{groveId}/agent", groveId))
            .andExpect(status().isNoContent());
    }

    @Test
    void agentAccess_cleared_returns403() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.agentAccess(groveId)).thenReturn(GatewayGroveService.AgentAccess.CLEARED);

        mockMvc.perform(get("/api/gateway/groves/{groveId}/agent", groveId))
            .andExpect(status().isForbidden());
    }

    @Test
    void agentAccess_unknown_returns404() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.agentAccess(groveId)).thenReturn(GatewayGroveService.AgentAccess.UNKNOWN);

        mockMvc.perform(get("/api/gateway/groves/{groveId}/agent", groveId))
            .andExpect(status().isNotFound());
    }

    @Test
    void listKeys_returnsKeys() throws Exception {
        UUID cultivatorId = UUID.randomUUID();
        when(service.listKeys(cultivatorId)).thenReturn(List.of(
            new GatewayKeyResponse(UUID.randomUUID(), "laptop", "ssh-ed25519 AAAA test@orchard.dev", "SHA256:abc")));

        mockMvc.perform(get("/api/gateway/cultivators/{id}/keys", cultivatorId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", hasSize(1)))
            .andExpect(jsonPath("$[0].name").value("laptop"))
            .andExpect(jsonPath("$[0].fingerprint").value("SHA256:abc"));
    }

    @Test
    void authorizeOwner_owner_returns200() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.authorizeOwner(groveId, "alice@example.com")).thenReturn(Optional.of(
            new GatewayRoute(groveId, UUID.randomUUID(), "FLOURISHING",
                new Vm("127.0.0.1", 22))));

        mockMvc.perform(post("/api/gateway/authorize-owner")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"groveId\":\"" + groveId + "\",\"email\":\"alice@example.com\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.groveId").value(groveId.toString()));
    }

    @Test
    void authorizeOwner_notOwner_returns403() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.authorizeOwner(groveId, "bob@example.com")).thenReturn(Optional.empty());
        when(service.exists(groveId)).thenReturn(true);

        mockMvc.perform(post("/api/gateway/authorize-owner")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"groveId\":\"" + groveId + "\",\"email\":\"bob@example.com\"}"))
            .andExpect(status().isForbidden());
    }

    @Test
    void authorizeOwner_unknownGrove_returns404() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.authorizeOwner(groveId, "alice@example.com")).thenReturn(Optional.empty());
        when(service.exists(groveId)).thenReturn(false);

        mockMvc.perform(post("/api/gateway/authorize-owner")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"groveId\":\"" + groveId + "\",\"email\":\"alice@example.com\"}"))
            .andExpect(status().isNotFound());
    }

    @Test
    void authorizeOwner_blankEmail_returns400() throws Exception {
        UUID groveId = UUID.randomUUID();

        mockMvc.perform(post("/api/gateway/authorize-owner")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"groveId\":\"" + groveId + "\",\"email\":\"\"}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void agentConnection_isRecorded_forAKnownGroveOnly() throws Exception {
        UUID groveId = UUID.randomUUID();
        when(service.reportAgentConnection(groveId, true)).thenReturn(true);

        mockMvc.perform(put("/api/gateway/groves/{groveId}/agent/connection", groveId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"connected\":true}"))
            .andExpect(status().isNoContent());
        mockMvc.perform(put("/api/gateway/groves/{groveId}/agent/connection", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content("{\"connected\":true}"))
            .andExpect(status().isNotFound());
    }
}
