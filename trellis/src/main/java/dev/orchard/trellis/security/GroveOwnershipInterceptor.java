package dev.orchard.trellis.security;

import dev.orchard.api.service.GroveService;
import dev.orchard.core.model.Grove;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.convert.ConversionException;
import org.springframework.core.convert.ConversionService;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.UUID;

/**
 * Answers 404 with an empty body for any grove-scoped route whose grove is absent or belongs to another
 * cultivator, so a caller cannot probe which grove ids exist and the answer never depends on the response
 * type the client accepts. An id that does not convert is answered 400; no request passes unchecked.
 */
@Component
public class GroveOwnershipInterceptor implements HandlerInterceptor {

    private static final String GROVE_ID = "groveId";
    private final GroveService groveService;
    private final ObjectProvider<ConversionService> conversionService;

    public GroveOwnershipInterceptor(GroveService groveService,
                                     @Qualifier("mvcConversionService") ObjectProvider<ConversionService> conversionService) {
        this.groveService = groveService;
        this.conversionService = conversionService;
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Map<String, String> variables =
            (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (variables == null || variables.isEmpty()) {
            return true;
        }
        UUID caller = CurrentCultivatorResolver.require(request);
        String raw = variables.get(GROVE_ID);
        UUID groveId = null;
        if (raw != null) {
            try {
                groveId = conversionService.getObject().convert(raw, UUID.class);
            } catch (ConversionException e) {
                response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                return false;
            }
        }
        boolean owned = groveId != null && groveService.getGrove(groveId)
            .map(Grove::cultivatorId)
            .filter(caller::equals)
            .isPresent();
        if (!owned) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return false;
        }
        return true;
    }
}
