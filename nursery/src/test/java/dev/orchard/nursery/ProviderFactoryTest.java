package dev.orchard.nursery;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.nursery.aws.Ec2GroveProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderFactoryTest {

    private final ProviderFactory factory =
        new ProviderFactory(new FruitGrower(), new DevcontainerCliConfig("0.87.0", 0, 0));

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void build_eachType_returnsProviderOfThatType(ProviderType type) {
        ProviderInstance instance = ProviderInstance.create("p", type, TestProviderConfigs.full(type));

        GroveProvider built = factory.build(instance);

        assertThat(built.type()).isEqualTo(type);
    }

    @Test
    void build_ec2_fullConfig_needsNoCredentialsAtConstruction() throws Exception {
        ProviderInstance instance = ProviderInstance.create(
            "ec2", ProviderType.AWS_EC2, TestProviderConfigs.full(ProviderType.AWS_EC2));

        GroveProvider built = factory.build(instance);

        assertThat(built).isInstanceOf(Ec2GroveProvider.class);
        ((Ec2GroveProvider) built).close();
    }
}
