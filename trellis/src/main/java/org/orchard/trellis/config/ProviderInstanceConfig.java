package org.orchard.trellis.config;

import org.orchard.nursery.DevcontainerCliConfig;
import org.orchard.nursery.FruitGrower;
import org.orchard.nursery.ProviderFactory;
import org.orchard.nursery.ProviderInstanceRegistry;
import org.orchard.nursery.woodshed.WoodshedSettings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class ProviderInstanceConfig {

    @Bean
    public ProviderFactory providerFactory(FruitGrower fruitGrower, DevcontainerCliConfig devcontainerCliConfig,
                                           WoodshedSettings woodshed,
                                           @Value("${orchard.acorn.enabled:true}") boolean acornEnabled) {
        return new ProviderFactory(fruitGrower, devcontainerCliConfig, woodshed, acornEnabled);
    }

    @Bean(destroyMethod = "close")
    public ProviderInstanceRegistry providerInstanceRegistry(
            ProviderFactory factory,
            @Value("${orchard.nursery.provider-close-grace:10m}") Duration closeGrace) {
        return new ProviderInstanceRegistry(factory, closeGrace);
    }
}
