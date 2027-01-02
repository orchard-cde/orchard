package org.orchard.nursery;

import org.orchard.core.model.ProviderInstance;
import org.orchard.core.model.ProviderType;
import org.orchard.nursery.woodshed.WoodshedSettings;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderFactoryTest {

    private final ProviderFactory factory =
        new ProviderFactory(new FruitGrower(), new DevcontainerCliConfig("0.87.0", 0, 0),
            new WoodshedSettings(null, null, null, null));

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void build_eachType_returnsProviderOfThatType(ProviderType type) throws Exception {
        ProviderInstance instance = ProviderInstance.create("p", type, TestProviderConfigs.full(type));

        GroveProvider built = factory.build(instance);

        assertThat(built.type()).isEqualTo(type);
        assertThat(built).isInstanceOf(AutoCloseable.class);
        ((AutoCloseable) built).close();
    }

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void build_eachType_carriesTheInstanceIdAndName(ProviderType type) throws Exception {
        ProviderInstance instance = ProviderInstance.create("p", type, TestProviderConfigs.full(type));

        GroveProvider built = factory.build(instance);

        assertThat(built.id()).isEqualTo(instance.id());
        assertThat(built.name()).isEqualTo("p");
        ((AutoCloseable) built).close();
    }
}
