package dev.orchard.api.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ClassPathResource;

/** Acorn is on for container groves unless something turns it off. */
class AcornDefaultsTest {

    @Test
    void properties_enableAcornByDefault() {
        assertThat(new AcornProperties().isEnabled()).isTrue();
    }

    @Test
    void shippedConfiguration_enablesAcornByDefault() {
        assertThat(resolvedEnabled("application.yml")).isEqualTo("true");
    }

    /** dev-server turns acorn on itself, and only when it also runs the gateway. */
    @Test
    void devServerProfile_leavesAcornOffUnlessAskedFor() {
        assertThat(resolvedEnabled("application-devserver.yml")).isEqualTo("false");
    }

    /** Resolves against the file alone, so an ORCHARD_ACORN_ENABLED in the shell cannot decide it. */
    private static String resolvedEnabled(String resource) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(resource));
        MutablePropertySources sources = new MutablePropertySources();
        sources.addLast(new PropertiesPropertySource(resource, yaml.getObject()));
        return new PropertySourcesPropertyResolver(sources).getProperty("orchard.acorn.enabled");
    }
}
