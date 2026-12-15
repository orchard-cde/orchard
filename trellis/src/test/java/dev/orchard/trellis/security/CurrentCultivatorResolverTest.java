package dev.orchard.trellis.security;

import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletWebRequest;

import java.lang.reflect.Method;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CurrentCultivatorResolverTest {

    private final CurrentCultivatorResolver resolver = new CurrentCultivatorResolver();

    @SuppressWarnings("unused")
    private void handler(@CurrentCultivator UUID annotated, UUID plain, @CurrentCultivator String wrongType) {
    }

    private MethodParameter parameter(int index) throws NoSuchMethodException {
        Method method = CurrentCultivatorResolverTest.class
            .getDeclaredMethod("handler", UUID.class, UUID.class, String.class);
        return new MethodParameter(method, index);
    }

    @Test
    void supportsParameter_forEveryAnnotatedParameterAndNoOther() throws Exception {
        assertTrue(resolver.supportsParameter(parameter(0)));
        assertFalse(resolver.supportsParameter(parameter(1)));
        assertTrue(resolver.supportsParameter(parameter(2)));
    }

    @Test
    void resolveArgument_forAMistypedParameter_refusesInsteadOfReadingTheRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(CurrentCultivatorResolver.ATTRIBUTE, UUID.randomUUID());
        request.setParameter("cultivatorId", "client-chosen");

        IllegalStateException refused = assertThrows(IllegalStateException.class, () ->
            resolver.resolveArgument(parameter(2), null, new ServletWebRequest(request), null));

        assertTrue(refused.getMessage().contains("handler"));
        assertTrue(refused.getMessage().contains("String"));
    }

    @Test
    void require_returnsTheAttribute() {
        UUID id = UUID.randomUUID();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(CurrentCultivatorResolver.ATTRIBUTE, id);

        assertEquals(id, CurrentCultivatorResolver.require(request));
    }

    @Test
    void require_withoutAttribute_throws() {
        assertThrows(MissingCultivatorException.class,
            () -> CurrentCultivatorResolver.require(new MockHttpServletRequest()));
    }

    @Test
    void resolveArgument_readsTheRequestAttribute() throws Exception {
        UUID id = UUID.randomUUID();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(CurrentCultivatorResolver.ATTRIBUTE, id);

        Object resolved = resolver.resolveArgument(parameter(0), null, new ServletWebRequest(request), null);

        assertEquals(id, resolved);
    }

    @Test
    void resolveArgument_withoutAttribute_throws() {
        assertThrows(MissingCultivatorException.class, () ->
            resolver.resolveArgument(parameter(0), null, new ServletWebRequest(new MockHttpServletRequest()), null));
    }
}
