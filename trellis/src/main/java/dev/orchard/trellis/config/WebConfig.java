package dev.orchard.trellis.config;

import dev.orchard.trellis.security.CurrentCultivatorResolver;
import dev.orchard.trellis.security.GroveOwnershipInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final GroveOwnershipInterceptor groveOwnershipInterceptor;

    public WebConfig(GroveOwnershipInterceptor groveOwnershipInterceptor) {
        this.groveOwnershipInterceptor = groveOwnershipInterceptor;
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new CurrentCultivatorResolver());
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(groveOwnershipInterceptor)
            .addPathPatterns("/api/groves/{groveId}", "/api/groves/{groveId}/**");
    }
}
