package org.orchard.gateway.acorn;

import org.orchard.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.function.Consumer;

/**
 * Boots the acorn TLS listener: a TLS listener beside the SSH
 * relay and the actuator port, answering only {@code /acorn/v1/connect}
 * upgrades. Each accepted socket runs on its own virtual thread via
 * {@link AcornEndpoint#handle(Socket)}.
 */
@Configuration
public class AcornListenerConfig {

    private static final Logger log = LoggerFactory.getLogger(AcornListenerConfig.class);

    private static final Duration ACCEPT_BACKOFF = Duration.ofSeconds(1);

    /** The running listener; closing it stops the accept loop and the socket. */
    public static final class AcornServerHandle implements AutoCloseable {
        private final ServerSocket server;
        private final Thread acceptThread;

        private AcornServerHandle(ServerSocket server, Thread acceptThread) {
            this.server = server;
            this.acceptThread = acceptThread;
        }

        /** The listening port, or -1 when acorn is disabled because it could not start. */
        public int boundPort() {
            return server == null ? -1 : server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            if (server != null) {
                server.close();
                acceptThread.interrupt();
            }
        }
    }

    @Bean(destroyMethod = "close")
    AcornServerHandle acornServer(GatewayProperties properties, AcornEndpoint endpoint) throws Exception {
        try {
            return listen(properties, endpoint);
        } catch (Exception e) {
            // A certificate the operator named must work. Otherwise acorn alone is lost:
            // a taken port or an unwritable CA directory must not stop VM and pod SSH.
            if (properties.getAcornTlsCert() != null && !properties.getAcornTlsCert().isBlank()) {
                throw e;
            }
            log.error("acorn is disabled; container groves are unreachable: listener on {}:{} failed to start",
                    properties.getAcornBindAddress(), properties.getAcornPort(), e);
            return new AcornServerHandle(null, null);
        }
    }

    private AcornServerHandle listen(GatewayProperties properties, AcornEndpoint endpoint) throws Exception {
        SSLSocketFactory tls = AcornTls.load(properties).sslContext().getSocketFactory();
        // A plain listener, with TLS layered on each socket, so a stuck link can be dropped
        // by closing the raw socket without waiting on the TLS layer.
        ServerSocket server = new ServerSocket();
        try {
            server.bind(new InetSocketAddress(properties.getAcornBindAddress(), properties.getAcornPort()));
        } catch (IOException e) {
            server.close();
            throw e;
        }

        Thread acceptThread = Thread.ofPlatform().daemon(true).name("acorn-accept").start(() -> acceptLoop(server,
                raw -> Thread.ofVirtual().name("acorn-connection").start(() -> {
                    try {
                        // Small WINDOW frames must not wait on the agent's delayed ACK.
                        raw.setTcpNoDelay(true);
                        endpoint.handle(tls.createSocket(raw, (InputStream) null, true), raw);
                    } catch (IOException e) {
                        log.debug("acorn TLS setup failed: {}", e.getMessage());
                        try {
                            raw.close();
                        } catch (IOException ignored) {
                            // Already gone.
                        }
                    }
                }), ACCEPT_BACKOFF));

        log.info("acorn listener on {}:{} ({} only)",
                properties.getAcornBindAddress(), server.getLocalPort(), AcornEndpoint.CONNECT_PATH);
        return new AcornServerHandle(server, acceptThread);
    }

    /** Accepts until the server is closed; a failed accept (out of descriptors, say) is retried. */
    static void acceptLoop(ServerSocket server, Consumer<Socket> connections, Duration backoff) {
        while (!server.isClosed()) {
            try {
                connections.accept(server.accept());
            } catch (IOException e) {
                if (server.isClosed()) {
                    return;
                }
                log.warn("acorn accept failed, retrying: {}", e.getMessage());
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }
}
