package dev.orchard.api.controller;

import dev.orchard.api.dto.SecretWarning;
import dev.orchard.api.service.GatewayGroveService;
import dev.orchard.api.service.GroveService;
import dev.orchard.api.service.SecretService;
import dev.orchard.core.model.Grove;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.VmPlot;
import dev.orchard.core.model.VmSpec;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.trellis.config.WebConfig;
import dev.orchard.trellis.security.GroveOwnershipInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(GroveController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import({GroveController.class, GlobalExceptionHandler.class, WebConfig.class, GroveOwnershipInterceptor.class})
class GroveControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private GroveService groveService;

    @MockitoBean
    private GatewayGroveService gatewayGroveService;

    @MockitoBean
    private SecretService secretService;

    @MockitoBean
    private ProviderInstanceRegistry registry;

    private static final UUID OWNER = UUID.randomUUID();

    private static final UUID QEMU_ID = UUID.fromString("7ea09182-b324-45d6-8f02-6d7e8f900112");

    @Test
    void plantGrove_withoutCultivator_returns401() throws Exception {
        mockMvc.perform(post("/api/groves")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"repositoryUrl\":\"https://example.com/r.git\"}"))
            .andExpect(status().isUnauthorized())
            .andExpect(content().string(""));
    }

    @Test
    void listGroves_withoutCultivator_returns401() throws Exception {
        mockMvc.perform(get("/api/groves"))
            .andExpect(status().isUnauthorized())
            .andExpect(content().string(""));
    }

    @Test
    void getGrove_includesMissingSecrets() throws Exception {
        Grove grove = grove();
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));
        when(secretService.missingFor(eq(grove.cultivatorId()), any()))
            .thenReturn(List.of(new SecretWarning("GITHUB_TOKEN", "a token", "https://docs.example/t")));

        mockMvc.perform(get("/api/groves/{groveId}", grove.id())
                .requestAttr("cultivatorId", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.missingSecrets[0].name").value("GITHUB_TOKEN"))
            .andExpect(jsonPath("$.missingSecrets[0].description").value("a token"))
            .andExpect(jsonPath("$.missingSecrets[0].documentationUrl").value("https://docs.example/t"));
    }

    @Test
    void getGrove_noDeclaredSecrets_emptyArray() throws Exception {
        Grove grove = grove();
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));
        when(secretService.missingFor(any(), any())).thenReturn(List.of());

        mockMvc.perform(get("/api/groves/{groveId}", grove.id())
                .requestAttr("cultivatorId", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.missingSecrets").isArray())
            .andExpect(jsonPath("$.missingSecrets").isEmpty());
    }

    @Test
    void getGrove_plotCarriesTheOwningInstancesName() throws Exception {
        Grove grove = grove().withPlot(vmPlot(UUID.randomUUID(), "10.0.0.5"));
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));
        when(registry.get(QEMU_ID)).thenReturn(Optional.of(new ProviderInstance(QEMU_ID, "qemu-local",
            ProviderType.QEMU_LOCAL, java.util.Map.of(), true, 1, Instant.EPOCH, Instant.EPOCH)));

        mockMvc.perform(get("/api/groves/{groveId}", grove.id())
                .requestAttr("cultivatorId", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.plot.providerId").value(QEMU_ID.toString()))
            .andExpect(jsonPath("$.plot.providerName").value("qemu-local"));
    }

    @Test
    void getGrove_deletedInstance_providerNameIsNull() throws Exception {
        Grove grove = grove().withPlot(vmPlot(UUID.randomUUID(), "10.0.0.5"));
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));
        when(registry.get(QEMU_ID)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/groves/{groveId}", grove.id())
                .requestAttr("cultivatorId", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.plot.providerId").value(QEMU_ID.toString()))
            .andExpect(jsonPath("$.plot.providerName").doesNotExist());
    }

    @Test
    void sshConfig_blockPresent_returnsIt() throws Exception {
        Grove grove = grove();
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));
        when(gatewayGroveService.sshConfig(grove)).thenReturn(Optional.of("gateway block\n"));

        mockMvc.perform(get("/api/groves/{groveId}/ssh-config", grove.id())
                .requestAttr("cultivatorId", OWNER))
            .andExpect(status().isOk())
            .andExpect(content().string("gateway block\n"));
    }

    @Test
    void sshConfig_noBlock_returns503() throws Exception {
        Grove grove = grove();
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));
        when(gatewayGroveService.sshConfig(grove)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/groves/{groveId}/ssh-config", grove.id())
                .requestAttr("cultivatorId", OWNER))
            .andExpect(status().isServiceUnavailable())
            .andExpect(content().string("Grove plot is not ready yet"));
    }

    private static Grove grove() {
        return Grove.plant(OWNER, "g", "https://github.com/test/repo", "main");
    }

    private static VmPlot vmPlot(UUID groveId, String host) {
        return new VmPlot(UUID.randomUUID(), groveId, QEMU_ID, "vm-1", PlotState.ROOTED,
            Instant.now(), Instant.now(), host, 2222, List.of(), VmSpec.small());
    }

    @Test
    void getGrove_carriesAcornHealth() throws Exception {
        Grove grove = grove();
        when(groveService.getGrove(grove.id())).thenReturn(Optional.of(grove));
        when(gatewayGroveService.acornHealth(grove)).thenReturn(
            new dev.orchard.api.dto.AcornHealth(false, Instant.parse("2026-12-30T00:00:00Z")));

        mockMvc.perform(get("/api/groves/{groveId}", grove.id())
                .requestAttr("cultivatorId", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.acorn.connected").value(false))
            .andExpect(jsonPath("$.acorn.since").value("2026-12-30T00:00:00Z"));
    }
}
