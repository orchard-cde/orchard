package dev.orchard.core.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderTypeTest {

    @Test
    void idsMatchTheExistingProviderIdStrings() {
        assertThat(ProviderType.QEMU_LOCAL.id()).isEqualTo("qemu-local");
        assertThat(ProviderType.AWS_EC2.id()).isEqualTo("aws-ec2");
        assertThat(ProviderType.AZURE_VM.id()).isEqualTo("azure-vm");
        assertThat(ProviderType.GCP_COMPUTE.id()).isEqualTo("gcp-compute");
    }

    @Test
    void fromId_knownId_returnsConstant() {
        assertThat(ProviderType.fromId("qemu-local")).isEqualTo(ProviderType.QEMU_LOCAL);
        assertThat(ProviderType.fromId("aws-ec2")).isEqualTo(ProviderType.AWS_EC2);
        assertThat(ProviderType.fromId("azure-vm")).isEqualTo(ProviderType.AZURE_VM);
        assertThat(ProviderType.fromId("gcp-compute")).isEqualTo(ProviderType.GCP_COMPUTE);
        assertThat(ProviderType.fromId("container")).isEqualTo(ProviderType.CONTAINER);
    }

    @Test
    void fromId_unknown_throwsListingIds() {
        assertThatThrownBy(() -> ProviderType.fromId("nope"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("nope")
            .hasMessageContaining("qemu-local")
            .hasMessageContaining("container");
    }

    @Test
    void fromId_enumName_rejected() {
        assertThatThrownBy(() -> ProviderType.fromId("AWS_EC2"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
