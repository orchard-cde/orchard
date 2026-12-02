package dev.orchard.trellis.config;

import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.nursery.ProviderFactory;
import dev.orchard.nursery.ProviderInstanceRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ProviderInstanceConfig {

    @Bean
    public ProviderFactory providerFactory(FruitGrower fruitGrower, DevcontainerCliConfig devcontainerCliConfig) {
        return new ProviderFactory(fruitGrower, devcontainerCliConfig);
    }

    @Bean(destroyMethod = "close")
    public ProviderInstanceRegistry providerInstanceRegistry(ProviderFactory factory) {
        return new ProviderInstanceRegistry(factory);
    }
}
