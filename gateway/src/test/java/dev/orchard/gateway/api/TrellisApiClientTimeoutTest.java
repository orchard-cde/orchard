package dev.orchard.gateway.api;

import dev.orchard.gateway.auth.FenceTokenClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TrellisApiClientTimeoutTest {

    /** A hung trellis must not hold up the one thread that rechecks every grove. */
    @Test
    @Timeout(20)
    void aServerThatNeverAnswersTimesOut() throws Exception {
        FenceTokenClient tokens = mock(FenceTokenClient.class);
        when(tokens.accessToken()).thenReturn("token");
        try (ServerSocket silent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            var client = new TrellisApiClient(TrellisApiClient.buildRestClient(
                    "http://localhost:" + silent.getLocalPort(), tokens, Duration.ofMillis(300)), null);

            assertThatThrownBy(() -> client.agentStatus(UUID.randomUUID())).isInstanceOf(RuntimeException.class);
        }
    }
}
