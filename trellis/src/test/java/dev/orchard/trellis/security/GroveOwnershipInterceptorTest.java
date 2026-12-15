package dev.orchard.trellis.security;

import dev.orchard.api.service.GroveService;
import dev.orchard.core.model.Grove;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.convert.ConversionService;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GroveOwnershipInterceptorTest {

    private final GroveService groveService = mock(GroveService.class);
    private final GroveOwnershipInterceptor interceptor = new GroveOwnershipInterceptor(groveService, conversionServiceProvider());

    private static ObjectProvider<ConversionService> conversionServiceProvider() {
        DefaultFormattingConversionService service = new DefaultFormattingConversionService();
        return new ObjectProvider<>() {
            @Override
            public ConversionService getObject() {
                return service;
            }
        };
    }

    private MockHttpServletRequest request(Map<String, String> templateVariables) {
        MockHttpServletRequest request = requestWithoutCultivator(templateVariables);
        request.setAttribute(CurrentCultivatorResolver.ATTRIBUTE, UUID.randomUUID());
        return request;
    }

    private MockHttpServletRequest requestWithoutCultivator(Map<String, String> templateVariables) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (templateVariables != null) {
            request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, templateVariables);
        }
        return request;
    }

    @Test
    void variablesWithoutGroveId_failsClosedWithoutLookup() throws Exception {
        MockHttpServletRequest request = request(Map.of("id", UUID.randomUUID().toString()));

        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(404, response.getStatus());
        assertEquals("", response.getContentAsString());
        verifyNoInteractions(groveService);
    }

    @Test
    void blankGroveId_failsClosedWithoutLookup() throws Exception {
        MockHttpServletRequest request = request(Map.of("groveId", "  "));

        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(404, response.getStatus());
        assertEquals("", response.getContentAsString());
        verifyNoInteractions(groveService);
    }

    @Test
    void variablesWithoutGroveId_withoutCultivator_throwsMissingCultivator() {
        MockHttpServletRequest request = requestWithoutCultivator(Map.of("id", UUID.randomUUID().toString()));

        assertThrows(MissingCultivatorException.class,
            () -> interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));

        verifyNoInteractions(groveService);
    }

    @Test
    void blankGroveId_withoutCultivator_throwsMissingCultivator() {
        MockHttpServletRequest request = requestWithoutCultivator(Map.of("groveId", "  "));

        assertThrows(MissingCultivatorException.class,
            () -> interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));

        verifyNoInteractions(groveService);
    }

    @Test
    void noTemplateVariables_passesThrough() {
        assertTrue(interceptor.preHandle(request(null), new MockHttpServletResponse(), new Object()));

        verifyNoInteractions(groveService);
    }

    @Test
    void unconvertibleGroveId_gets400WithoutLookup() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request(Map.of("groveId", "not-a-uuid")), response, new Object()));
        assertEquals(400, response.getStatus());
        assertEquals("", response.getContentAsString());
        verifyNoInteractions(groveService);
    }

    @Test
    void unconvertibleGroveId_withoutCultivator_throwsMissingCultivator() {
        MockHttpServletRequest request = requestWithoutCultivator(Map.of("groveId", "not-a-uuid"));

        assertThrows(MissingCultivatorException.class,
            () -> interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
    }

    @Test
    void absentGrove_andForeignGrove_answerIdentically() throws Exception {
        UUID groveId = UUID.randomUUID();
        MockHttpServletRequest request = request(Map.of("groveId", groveId.toString()));
        MockHttpServletResponse absent = new MockHttpServletResponse();
        MockHttpServletResponse foreign = new MockHttpServletResponse();

        when(groveService.getGrove(groveId)).thenReturn(Optional.empty());
        assertFalse(interceptor.preHandle(request, absent, new Object()));
        when(groveService.getGrove(groveId)).thenReturn(Optional.of(
            Grove.plant(UUID.randomUUID(), "g", "https://example.invalid/r.git", "main")));
        assertFalse(interceptor.preHandle(request, foreign, new Object()));

        assertEquals(404, absent.getStatus());
        assertEquals(404, foreign.getStatus());
        assertEquals("", absent.getContentAsString());
        assertEquals("", foreign.getContentAsString());
    }
}
