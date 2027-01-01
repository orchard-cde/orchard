package org.orchard.trellis.config;

import org.orchard.apiary.BeeKeeper;
import org.orchard.apiary.BeeKeeperRegistry;
import org.orchard.apiary.adapter.ClaudeCodeBeeKeeper;
import org.orchard.apiary.adapter.OpencodeBeeKeeper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class ApiaryConfig {

    private static final Logger log = LoggerFactory.getLogger(ApiaryConfig.class);

    @Bean
    public BeeKeeperRegistry beeKeeperRegistry(List<BeeKeeper> keepers) {
        BeeKeeperRegistry registry = new BeeKeeperRegistry();
        for (BeeKeeper keeper : keepers) {
            registry.register(keeper);
            log.info("Registered bee keeper: {}", keeper.getBeeType());
        }
        return registry;
    }

    @Bean
    public OpencodeBeeKeeper opencodeBeeKeeper() {
        return new OpencodeBeeKeeper();
    }

    @Bean
    @ConditionalOnProperty(prefix = "orchard.apiary.claude-code", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    public ClaudeCodeBeeKeeper claudeCodeBeeKeeper() {
        return new ClaudeCodeBeeKeeper();
    }
}
