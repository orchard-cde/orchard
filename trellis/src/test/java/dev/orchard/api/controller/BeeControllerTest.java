package dev.orchard.api.controller;

import dev.orchard.api.service.BeeService;
import dev.orchard.core.model.*;
import dev.orchard.trellis.config.WebConfig;
import dev.orchard.trellis.security.GroveOwnershipInterceptor;
import dev.orchard.api.service.GroveService;
import org.junit.jupiter.api.BeforeEach;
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

import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(BeeController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import({BeeController.class, GlobalExceptionHandler.class, WebConfig.class, GroveOwnershipInterceptor.class})
class BeeControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private GroveService groveService;

    @MockitoBean
    private BeeService beeService;

    private final UUID cultivatorId = UUID.randomUUID();
    private final Grove grove = Grove.plant(cultivatorId, "g", "https://github.com/test/repo", "main");
    private final UUID groveId = grove.id();
    private final UUID beeId = UUID.randomUUID();

    @BeforeEach
    void ownedGrove() {
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(grove));
    }

    @Test
    void createBee_returns202() throws Exception {
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE));
        when(beeService.attachBee(eq(groveId), any(), any())).thenReturn(bee);

        mockMvc.perform(post("/api/groves/{groveId}/bees", groveId)
                .requestAttr("cultivatorId", cultivatorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"beeType\":\"CLAUDE_CODE\"}"))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.state").value("HATCHING"))
            .andExpect(jsonPath("$.type").value("CLAUDE_CODE"));
    }

    @Test
    void createBee_noCultivatorAttribute_returns401() throws Exception {
        mockMvc.perform(post("/api/groves/{groveId}/bees", groveId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"beeType\":\"CLAUDE_CODE\"}"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void createBee_groveNotFlourishing_returns409() throws Exception {
        when(beeService.attachBee(eq(groveId), any(), any()))
            .thenThrow(new IllegalStateException("Grove must be FLOURISHING"));

        mockMvc.perform(post("/api/groves/{groveId}/bees", groveId)
                .requestAttr("cultivatorId", cultivatorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"beeType\":\"CLAUDE_CODE\"}"))
            .andExpect(status().isConflict());
    }

    @Test
    void createBee_unregisteredBeeType_returns400() throws Exception {
        when(beeService.attachBee(eq(groveId), any(), any()))
            .thenThrow(new IllegalArgumentException("No BeeKeeper registered for bee type: CLAUDE_CODE"));

        mockMvc.perform(post("/api/groves/{groveId}/bees", groveId)
                .requestAttr("cultivatorId", cultivatorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"beeType\":\"CLAUDE_CODE\"}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void listBees_returnsAll() throws Exception {
        Bee bee1 = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE));
        Bee bee2 = Bee.hatching(groveId, BeeSpec.of(BeeType.GEMINI));
        when(beeService.listBees(groveId)).thenReturn(List.of(bee1, bee2));

        mockMvc.perform(get("/api/groves/{groveId}/bees", groveId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", hasSize(2)));
    }

    @Test
    void getBee_found() throws Exception {
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE));
        when(beeService.getBee(groveId, beeId)).thenReturn(Optional.of(bee));

        mockMvc.perform(get("/api/groves/{groveId}/bees/{beeId}", groveId, beeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("HATCHING"));
    }

    @Test
    void getBee_notFound_returns404() throws Exception {
        when(beeService.getBee(groveId, beeId)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/groves/{groveId}/bees/{beeId}", groveId, beeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isNotFound());
    }

    @Test
    void wakeBee_found() throws Exception {
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE))
            .withState(BeeState.BUZZING);
        when(beeService.wake(groveId, beeId)).thenReturn(Optional.of(bee));

        mockMvc.perform(post("/api/groves/{groveId}/bees/{beeId}/actions/wake", groveId, beeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("BUZZING"));
    }

    @Test
    void smokeBee_found() throws Exception {
        Bee bee = Bee.hatching(groveId, BeeSpec.of(BeeType.CLAUDE_CODE))
            .withState(BeeState.SMOKED);
        when(beeService.smoke(groveId, beeId)).thenReturn(Optional.of(bee));

        mockMvc.perform(post("/api/groves/{groveId}/bees/{beeId}/actions/smoke", groveId, beeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("SMOKED"));
    }

    @Test
    void getBee_beeOfAnotherGrove_returns404() throws Exception {
        UUID foreignBeeId = UUID.randomUUID();
        when(beeService.getBee(groveId, foreignBeeId)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/groves/{groveId}/bees/{beeId}", groveId, foreignBeeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isNotFound());

        verify(beeService).getBee(groveId, foreignBeeId);
    }

    @Test
    void wakeBee_beeOfAnotherGrove_returns404() throws Exception {
        UUID foreignBeeId = UUID.randomUUID();
        when(beeService.wake(groveId, foreignBeeId)).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/groves/{groveId}/bees/{beeId}/actions/wake", groveId, foreignBeeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isNotFound());

        verify(beeService).wake(groveId, foreignBeeId);
    }

    @Test
    void smokeBee_beeOfAnotherGrove_returns404() throws Exception {
        UUID foreignBeeId = UUID.randomUUID();
        when(beeService.smoke(groveId, foreignBeeId)).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/groves/{groveId}/bees/{beeId}/actions/smoke", groveId, foreignBeeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isNotFound());

        verify(beeService).smoke(groveId, foreignBeeId);
    }

    @Test
    void removeBee_returns204WithNoBody() throws Exception {
        when(beeService.removeBee(groveId, beeId)).thenReturn(true);

        mockMvc.perform(delete("/api/groves/{groveId}/bees/{beeId}", groveId, beeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isNoContent())
            .andExpect(content().string(""));
    }

    @Test
    void removeBee_notFound_returns404() throws Exception {
        when(beeService.removeBee(groveId, beeId)).thenReturn(false);

        mockMvc.perform(delete("/api/groves/{groveId}/bees/{beeId}", groveId, beeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isNotFound());
    }

    @Test
    void removeBee_beeStillRunning_returns409() throws Exception {
        when(beeService.removeBee(groveId, beeId)).thenThrow(new IllegalStateException(
            "Bee " + beeId + " was not in a removable state (HIBERNATING or SMOKED) when "
                + "removal was attempted; state now: BUZZING"));

        mockMvc.perform(delete("/api/groves/{groveId}/bees/{beeId}", groveId, beeId)
                .requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.message", containsString("HIBERNATING or SMOKED")));
    }
}
