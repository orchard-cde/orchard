package dev.orchard.trellis.config;

import dev.orchard.nursery.DevcontainerCli;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class NurseryConfig {

    @Bean
    public DevcontainerCli devcontainerCli(DevcontainerCliConfig config) {
        return new DevcontainerCli(config);
    }

    @Bean
    public FruitGrower fruitGrower(
            DevcontainerCli devcontainerCli,
            @Value("${orchard.nursery.use-devcontainer-cli:true}") boolean useDevcontainerCli,
            ApplicationEventPublisher events) {
        return new FruitGrower(devcontainerCli, useDevcontainerCli, events);
    }
}
