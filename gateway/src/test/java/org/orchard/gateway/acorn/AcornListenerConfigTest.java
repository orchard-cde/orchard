package org.orchard.gateway.acorn;

import org.orchard.gateway.config.GatewayProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class AcornListenerConfigTest {

    @Test
    void aFailedAcceptDoesNotStopTheListener() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Socket client = new Socket();
        try (ServerSocket server = new ServerSocket() {
            @Override
            public Socket accept() throws IOException {
                switch (calls.incrementAndGet()) {
                    case 1 -> throw new IOException("Too many open files");
                    case 2 -> throw new java.net.SocketException("Connection reset");
                    case 3 -> {
                        return client;
                    }
                    default -> {
                        close();
                        throw new java.net.SocketException("closed");
                    }
                }
            }
        }) {
            CompletableFuture<Socket> accepted = new CompletableFuture<>();
            Thread loop = Thread.ofVirtual().start(
                    () -> AcornListenerConfig.acceptLoop(server, accepted::complete, Duration.ofMillis(1)));

            assertThat(accepted.get(5, TimeUnit.SECONDS)).isSameAs(client);
            assertThat(loop.join(Duration.ofSeconds(5))).isTrue();
        }
    }

    private static GatewayProperties propertiesOn(int port, Path dir) {
        GatewayProperties properties = new GatewayProperties();
        properties.setAcornBindAddress("127.0.0.1");
        properties.setAcornPort(port);
        properties.setAcornCaPath(dir.resolve("gateway-ca.pem").toString());
        return properties;
    }

    @Test
    void anAcceptedSocketSendsWithoutWaitingToCoalesce(@TempDir Path dir) throws Exception {
        AcornEndpoint endpoint = mock(AcornEndpoint.class);
        CompletableFuture<Boolean> noDelay = new CompletableFuture<>();
        doAnswer(invocation -> {
            try (Socket accepted = invocation.getArgument(1)) {
                noDelay.complete(accepted.getTcpNoDelay());
            }
            return null;
        }).when(endpoint).handle(any(), any());

        try (var handle = new AcornListenerConfig().acornServer(propertiesOn(0, dir), endpoint);
             Socket client = new Socket("127.0.0.1", handle.boundPort())) {
            assertThat(noDelay.get(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aTakenPortDisablesAcornInsteadOfStoppingTheGateway(@TempDir Path dir) throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
             var handle = new AcornListenerConfig()
                     .acornServer(propertiesOn(taken.getLocalPort(), dir), mock(AcornEndpoint.class))) {
            assertThat(handle.boundPort()).isEqualTo(-1);
        }
    }

    @Test
    void aBrokenOperatorCertificateStillStopsTheGateway(@TempDir Path dir) {
        GatewayProperties properties = propertiesOn(0, dir);
        properties.setAcornTlsCert(dir.resolve("missing.pem").toString());
        properties.setAcornTlsKey(dir.resolve("missing-key.pem").toString());

        assertThatThrownBy(() -> new AcornListenerConfig().acornServer(properties, mock(AcornEndpoint.class)))
                .isInstanceOf(Exception.class);
    }
}
