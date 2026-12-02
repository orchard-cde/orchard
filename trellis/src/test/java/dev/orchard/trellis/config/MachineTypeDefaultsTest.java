package dev.orchard.trellis.config;

import dev.orchard.nursery.aws.Ec2Config;
import dev.orchard.nursery.azure.AzureConfig;
import dev.orchard.nursery.gcp.GoogleComputeConfig;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MachineTypeDefaultsTest {

    @Test
    void ec2PropertyDefaultsMatchRecordDefaults() {
        assertThat(new NurseryConfig.AwsConfigProperties().getInstanceTypeMapping())
            .isEqualTo(new Ec2Config(null, null, null, null, null, null, null, null).machineTypeMapping());
    }

    @Test
    void gcpPropertyDefaultsMatchRecordDefaults() {
        assertThat(new NurseryConfig.GcpConfigProperties().getMachineTypeMapping())
            .isEqualTo(new GoogleComputeConfig(null, null, null, null, null).machineTypeMapping());
    }

    @Test
    void azurePropertyDefaultsMatchRecordDefaults() {
        assertThat(new NurseryConfig.AzureConfigProperties().getVmSizeMapping())
            .isEqualTo(new AzureConfig(null, null, null, null).machineTypeMapping());
    }
}
