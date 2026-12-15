package dev.orchard.trellis.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.util.UUID;

public class CurrentCultivatorResolver implements HandlerMethodArgumentResolver {

    /** Request attribute the auth filters set to the authenticated cultivator's id. */
    public static final String ATTRIBUTE = "cultivatorId";

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(CurrentCultivator.class);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        if (!UUID.class.equals(parameter.getParameterType())) {
            throw new IllegalStateException("@CurrentCultivator parameter " + parameter.getParameterIndex() + " of "
                + parameter.getExecutable().toGenericString() + " must be a UUID, not "
                + parameter.getParameterType().getSimpleName());
        }
        return require(webRequest.getNativeRequest(HttpServletRequest.class));
    }

    public static UUID require(HttpServletRequest request) {
        UUID cultivatorId = (UUID) request.getAttribute(ATTRIBUTE);
        if (cultivatorId == null) {
            throw new MissingCultivatorException();
        }
        return cultivatorId;
    }
}
