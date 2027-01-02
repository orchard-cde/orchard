package org.orchard.woodshed.support;

import org.orchard.woodshed.config.WoodshedProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.HashMap;
import java.util.Map;

/** Settings bound as the server binds them, so that unset ones take the server's defaults. */
public final class BenchProperties {

    private static final String PREFIX = "orchard.woodshed";

    private BenchProperties() {
    }

    /** @param settings names relative to {@code orchard.woodshed}, such as {@code chunk-size} */
    public static WoodshedProperties bind(Map<String, String> settings) {
        Map<String, String> prefixed = new HashMap<>();
        settings.forEach((name, value) -> prefixed.put(PREFIX + "." + name, value));
        return new Binder(new MapConfigurationPropertySource(prefixed))
                .bindOrCreate(PREFIX, Bindable.of(WoodshedProperties.class));
    }
}
