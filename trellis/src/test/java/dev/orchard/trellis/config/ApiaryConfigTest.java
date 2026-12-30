package dev.orchard.trellis.config;

import dev.orchard.apiary.BeeKeeperRegistry;
import dev.orchard.core.model.BeeType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class ApiaryConfigTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(ApiaryConfig.class);

    @Test
    void registersOpencodeAndClaudeCodeByDefault() {
        runner.run(ctx -> {
            BeeKeeperRegistry registry = ctx.getBean(BeeKeeperRegistry.class);
            assertThat(registry.isRegistered(BeeType.OPENCODE)).isTrue();
            assertThat(registry.isRegistered(BeeType.CLAUDE_CODE)).isTrue();
        });
    }

    @Test
    void claudeCodeDisabledByProperty_leavesOnlyOpencode() {
        runner.withPropertyValues("orchard.apiary.claude-code.enabled=false").run(ctx -> {
            BeeKeeperRegistry registry = ctx.getBean(BeeKeeperRegistry.class);
            assertThat(registry.isRegistered(BeeType.OPENCODE)).isTrue();
            assertThat(registry.isRegistered(BeeType.CLAUDE_CODE)).isFalse();
        });
    }
}
