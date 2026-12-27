package dev.orchard.trellis.config;

import dev.orchard.nursery.woodshed.WoodshedDefaults;
import dev.orchard.trellis.OrchardApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WoodshedSettingsBindingTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(WoodshedDefaults.class)
    static class Settings {
    }

    @Test
    void theApplicationRegistersTheSettings() {
        assertThat(OrchardApplication.class.getAnnotation(EnableConfigurationProperties.class).value())
            .contains(WoodshedDefaults.class);
    }

    @Test
    void unsetIsOff() {
        runner(Map.of()).run(context -> assertThat(context.getBean(WoodshedDefaults.class))
            .isEqualTo(new WoodshedDefaults(null, null)));
    }

    @Test
    void environmentVariablesSetThem() {
        runner(Map.of("ORCHARD_WOODSHED_URL", "http://10.0.2.2:5050/", "ORCHARD_WOODSHED_REGISTRIES", "quay.io"))
            .run(context -> assertThat(context.getBean(WoodshedDefaults.class))
                .isEqualTo(new WoodshedDefaults("http://10.0.2.2:5050", "quay.io")));
    }

    @Test
    void invalidUrlFailsStartup() {
        runner(Map.of("ORCHARD_WOODSHED_URL", "http://x/path")).run(context -> assertThat(context)
            .getFailure().rootCause().hasMessageContaining("orchard.woodshed.url"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void blankRegistriesAreUnset(String registries) {
        runner(Map.of("ORCHARD_WOODSHED_REGISTRIES", registries))
            .run(context -> assertThat(context.getBean(WoodshedDefaults.class))
                .isEqualTo(new WoodshedDefaults(null, null)));
    }

    private static ApplicationContextRunner runner(Map<String, Object> environment) {
        return new ApplicationContextRunner()
            .withInitializer(context -> context.getEnvironment().getPropertySources().replace(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment)))
            .withUserConfiguration(Settings.class);
    }
}
