package dev.orchard.api.controller;

import dev.orchard.api.service.GatewayGroveService;
import dev.orchard.api.service.GroveService;
import dev.orchard.api.service.SecretService;
import dev.orchard.core.model.Grove;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.trellis.config.WebConfig;
import dev.orchard.trellis.security.GroveOwnershipInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.convert.converter.Converter;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.net.URI;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(GroveController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import({GroveController.class, GlobalExceptionHandler.class, WebConfig.class, GroveOwnershipInterceptor.class,
    GroveOwnershipConversionTest.BracedUuidConverterConfig.class})
class GroveOwnershipConversionTest {

    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final Grove GROVE = Grove.plant(OWNER, "g", "https://github.com/test/repo", "main");

    @TestConfiguration
    static class BracedUuidConverterConfig {
        @Bean
        Converter<String, UUID> bracedUuidConverter() {
            return source -> UUID.fromString(source.replaceAll("^\\{|}$", ""));
        }
    }

    private final MockMvc mockMvc;

    @MockitoBean
    private GroveService groveService;

    @MockitoBean
    private GatewayGroveService gatewayGroveService;

    @MockitoBean
    private SecretService secretService;

    @MockitoBean
    private ProviderInstanceRegistry registry;

    @Autowired
    GroveOwnershipConversionTest(MockMvc mockMvc) {
        this.mockMvc = mockMvc;
    }

    @Test
    void groveIdOnlyMvcsConverterAccepts_fromNonOwner_gets404() throws Exception {
        when(groveService.getGrove(GROVE.id())).thenReturn(Optional.of(GROVE));
        clearInvocations(secretService);
        URI bracedPath = URI.create("/api/groves/%7B" + GROVE.id() + "%7D");

        mockMvc.perform(MockMvcRequestBuilders.get(bracedPath).requestAttr("cultivatorId", OTHER))
            .andExpect(status().isNotFound());

        verify(groveService).getGrove(GROVE.id());
        verifyNoMoreInteractions(groveService, gatewayGroveService, secretService, registry);
    }
}
