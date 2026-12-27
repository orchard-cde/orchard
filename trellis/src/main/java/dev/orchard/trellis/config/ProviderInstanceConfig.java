package dev.orchard.trellis.config;

import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.nursery.ProviderFactory;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.nursery.woodshed.WoodshedDefaults;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class ProviderInstanceConfig {

    @Bean
    public ProviderFactory providerFactory(FruitGrower fruitGrower, DevcontainerCliConfig devcontainerCliConfig,
                                           WoodshedDefaults woodshedDefaults) {
        return new ProviderFactory(fruitGrower, devcontainerCliConfig, woodshedDefaults);
    }

    @Bean(destroyMethod = "close")
    public ProviderInstanceRegistry providerInstanceRegistry(
            ProviderFactory factory,
            @Value("${orchard.nursery.provider-close-grace:10m}") Duration closeGrace) {
        return new ProviderInstanceRegistry(factory, closeGrace);
    }
}
