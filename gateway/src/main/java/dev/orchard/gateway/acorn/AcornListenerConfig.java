package dev.orchard.gateway.acorn;

import dev.orchard.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;

/**
 * Boots the acorn TLS listener: a raw {@link SSLServerSocket} beside the SSH
 * relay and the actuator port, answering only {@code /acorn/v1/connect}
 * upgrades. Each accepted socket runs on its own virtual thread via
 * {@link AcornEndpoint#handle(Socket)}.
 */
@Configuration
public class AcornListenerConfig {

    private static final Logger log = LoggerFactory.getLogger(AcornListenerConfig.class);

    /** The running listener; closing it stops the accept loop and the socket. */
    public static final class AcornServerHandle implements AutoCloseable {
        private final SSLServerSocket server;
        private final Thread acceptThread;

        private AcornServerHandle(SSLServerSocket server, Thread acceptThread) {
            this.server = server;
            this.acceptThread = acceptThread;
        }

        public int boundPort() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
            acceptThread.interrupt();
        }
    }

    @Bean(destroyMethod = "close")
    AcornServerHandle acornServer(GatewayProperties properties, AcornEndpoint endpoint) throws Exception {
        AcornTls tls = AcornTls.load(properties);
        SSLServerSocketFactory factory = tls.sslContext().getServerSocketFactory();
        SSLServerSocket server = (SSLServerSocket) factory.createServerSocket();
        server.bind(new InetSocketAddress(properties.getAcornBindAddress(), properties.getAcornPort()));

        Thread acceptThread = Thread.ofPlatform().daemon(true).name("acorn-accept").start(() -> {
            while (!server.isClosed()) {
                Socket socket;
                try {
                    socket = server.accept();
                } catch (SocketException e) {
                    return;
                } catch (IOException e) {
                    log.warn("acorn accept failed: {}", e.getMessage());
                    return;
                }
                Thread.ofVirtual().name("acorn-connection").start(() -> endpoint.handle(socket));
            }
        });

        log.info("acorn listener on {}:{} ({} only)",
                properties.getAcornBindAddress(), server.getLocalPort(), AcornEndpoint.CONNECT_PATH);
        return new AcornServerHandle(server, acceptThread);
    }
}
