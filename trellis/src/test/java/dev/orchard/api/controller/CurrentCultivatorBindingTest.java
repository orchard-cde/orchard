package dev.orchard.api.controller;

import dev.orchard.api.service.GroveService;
import dev.orchard.trellis.config.WebConfig;
import dev.orchard.trellis.security.CurrentCultivator;
import dev.orchard.trellis.security.GroveOwnershipInterceptor;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(CurrentCultivatorBindingTest.Probe.class)
@AutoConfigureMockMvc(addFilters = false)
@Import({CurrentCultivatorBindingTest.Probe.class, WebConfig.class, GroveOwnershipInterceptor.class})
class CurrentCultivatorBindingTest {

    @RestController
    static class Probe {
        @GetMapping("/probe/typed")
        String typed(@CurrentCultivator UUID cultivatorId) {
            return cultivatorId.toString();
        }

        @GetMapping("/probe/mistyped")
        String mistyped(@CurrentCultivator String cultivatorId) {
            return String.valueOf(cultivatorId);
        }
    }

    private final MockMvc mockMvc;

    @MockitoBean
    private GroveService groveService;

    @Autowired
    CurrentCultivatorBindingTest(MockMvc mockMvc) {
        this.mockMvc = mockMvc;
    }

    @Test
    void uuidParameter_receivesTheAuthenticatedCultivator() throws Exception {
        UUID caller = UUID.randomUUID();

        mockMvc.perform(get("/probe/typed").requestAttr("cultivatorId", caller)
                .param("cultivatorId", UUID.randomUUID().toString()))
            .andExpect(status().isOk())
            .andExpect(content().string(caller.toString()));
    }

    @Test
    void mistypedParameter_neverReceivesTheQueryString() {
        UUID caller = UUID.randomUUID();
        String forged = UUID.randomUUID().toString();

        assertThatThrownBy(() -> mockMvc.perform(get("/probe/mistyped").requestAttr("cultivatorId", caller)
                .param("cultivatorId", forged)))
            .isInstanceOf(ServletException.class)
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain(forged));
    }
}
