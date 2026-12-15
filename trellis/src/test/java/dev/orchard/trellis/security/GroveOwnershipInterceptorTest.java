package dev.orchard.trellis.security;

import dev.orchard.api.service.GroveService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class GroveOwnershipInterceptorTest {

    private final GroveService groveService = mock(GroveService.class);
    private final GroveOwnershipInterceptor interceptor = new GroveOwnershipInterceptor(groveService);

    private MockHttpServletRequest request(Map<String, String> templateVariables) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(CurrentCultivatorResolver.ATTRIBUTE, UUID.randomUUID());
        if (templateVariables != null) {
            request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, templateVariables);
        }
        return request;
    }

    @Test
    void variablesWithoutGroveId_failsClosedWithoutLookup() {
        MockHttpServletRequest request = request(Map.of("id", UUID.randomUUID().toString()));

        assertThrows(NoSuchElementException.class,
            () -> interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));

        verifyNoInteractions(groveService);
    }

    @Test
    void blankGroveId_failsClosedWithoutLookup() {
        MockHttpServletRequest request = request(Map.of("groveId", "  "));

        assertThrows(NoSuchElementException.class,
            () -> interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));

        verifyNoInteractions(groveService);
    }

    @Test
    void noTemplateVariables_passesThrough() {
        assertTrue(interceptor.preHandle(request(null), new MockHttpServletResponse(), new Object()));

        verifyNoInteractions(groveService);
    }

    @Test
    void unconvertibleGroveId_passesThroughForTheControllerToReject() {
        assertTrue(interceptor.preHandle(request(Map.of("groveId", "not-a-uuid")),
            new MockHttpServletResponse(), new Object()));

        verifyNoInteractions(groveService);
    }
}
