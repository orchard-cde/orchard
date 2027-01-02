package org.orchard.trellis.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayAddressTest {

    @Test
    void aBlankAcornUrlIsTheDefault() {
        assertThat(new GatewayAddress("localhost", 2222, " ").acornUrl())
            .isEqualTo(GatewayAddress.DEFAULT_ACORN_URL);
    }

    @Test
    void anAcornUrlThatAcornWouldRefuseIsRejected() {
        for (String url : new String[] {"ws://gw:8443/acorn/v1/connect", "https://gw:8443/", "wss:///path", "gw:8443"}) {
            assertThatThrownBy(() -> new GatewayAddress("localhost", 2222, url))
                .as(url)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("wss://");
        }
    }
}
