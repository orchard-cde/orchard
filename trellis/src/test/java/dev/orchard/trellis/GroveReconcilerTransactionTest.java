package dev.orchard.trellis;

import dev.orchard.core.model.Grove;
import dev.orchard.core.model.GroveState;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.core.model.VmPlot;
import dev.orchard.roots.entity.GroveEntity;
import dev.orchard.roots.repository.GroveRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = OrchardApplication.class)
@ActiveProfiles("devserver")
class GroveReconcilerTransactionTest {

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:orchard-reconciler-transaction-" + System.nanoTime());
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("orchard.security.oauth2.enabled", () -> "false");
    }

    @Autowired private GroveReconciler reconciler;
    @Autowired private GroveRepository groveRepository;

    @Test
    void unreachableFlourishingGrove_isBlightedByTheRealRepositoryWithNoAmbientTransaction() {
        Grove grove = Grove.plant(UUID.randomUUID(), "unreachable", "https://example.com/r.git", "main");
        VmPlot plot = VmPlot.germinate(grove.id(), UUID.randomUUID(),
            SeedlingSpec.of("small", PlotSizes.DEFAULT.small(), null)).withState(PlotState.ROOTED);
        groveRepository.save(GroveEntity.fromModel(
            grove.withState(GroveState.FLOURISHING).withPlot(plot)));

        reconciler.run(null);

        assertThat(groveRepository.findById(grove.id()).orElseThrow().getState())
            .isEqualTo(GroveState.BLIGHTED);
    }
}
