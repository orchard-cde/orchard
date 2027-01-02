package org.orchard.gateway.server;

import org.orchard.gateway.auth.KeyAuthenticator;
import org.orchard.gateway.auth.OwnerTokenAuthenticator;
import org.orchard.gateway.config.GatewayProperties;
import org.orchard.gateway.acorn.AcornRegistry;
import org.orchard.gateway.relay.PtyAwareChannelSessionFactory;
import org.orchard.gateway.relay.RelayDirectTcpipFactory;
import org.orchard.gateway.relay.SeedlingRelay;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.sshd.common.channel.ChannelFactory;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.ServerBuilder;
import org.apache.sshd.server.SshServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Boots the MINA SSHD listener. This is the ONLY process that reaches seedling
 * port 22 (loopback, colocated with trellis). Spring Boot's own server.port is
 * admin/actuator only.
 */
@Component
public class GroveRelayServer {

    private static final Logger log = LoggerFactory.getLogger(GroveRelayServer.class);

    private final GatewayProperties properties;
    private final HostKeyProvider hostKeyProvider;
    private final KeyAuthenticator keyAuthenticator;
    private final OwnerTokenAuthenticator ownerTokenAuthenticator;
    private final SeedlingRelay seedlingRelay;
    private final AcornRegistry acorn;

    private SshServer server;

    public GroveRelayServer(GatewayProperties properties, HostKeyProvider hostKeyProvider,
                            KeyAuthenticator keyAuthenticator, OwnerTokenAuthenticator ownerTokenAuthenticator,
                            SeedlingRelay seedlingRelay, AcornRegistry acorn) {
        this.properties = properties;
        this.hostKeyProvider = hostKeyProvider;
        this.keyAuthenticator = keyAuthenticator;
        this.ownerTokenAuthenticator = ownerTokenAuthenticator;
        this.seedlingRelay = seedlingRelay;
        this.acorn = acorn;
    }

    @PostConstruct
    void start() throws Exception {
        server = SshServer.setUpDefaultServer();
        server.setPort(properties.getSshPort());
        // A relay waits as long as its channel is open for the client to take more output. By default MINA
        // fails a write after 30 seconds without window space, which loses output from a client that is
        // merely not reading, such as one behind a pager. Closing the channel still ends the wait.
        CoreModuleProperties.WAIT_FOR_SPACE_TIMEOUT.set(server, properties.getWaitForSpaceTimeout());
        server.setKeyPairProvider(hostKeyProvider);
        server.setPublickeyAuthenticator(keyAuthenticator);
        server.setPasswordAuthenticator(ownerTokenAuthenticator);

        server.setShellFactory(seedlingRelay.shellFactory());
        server.setCommandFactory(seedlingRelay.commandFactory());
        server.setSubsystemFactories(List.of(seedlingRelay.subsystemFactory()));

        List<ChannelFactory> factories = new ArrayList<>(ServerBuilder.DEFAULT_CHANNEL_FACTORIES);
        factories.replaceAll(f -> switch (f.getName()) {
            case "direct-tcpip" -> new RelayDirectTcpipFactory(seedlingRelay, acorn);
            case "session" -> new PtyAwareChannelSessionFactory();
            default -> f;
        });
        server.setChannelFactories(factories);

        server.start();
        log.info("Grove SSH relay listening on port {}", server.getPort());
    }

    @PreDestroy
    void stop() throws Exception {
        if (server != null && server.isStarted()) {
            server.stop();
        }
    }

    /** Actual bound port (useful when configured with port 0 in tests). */
    public int getBoundPort() {
        return server != null ? server.getPort() : -1;
    }
}
