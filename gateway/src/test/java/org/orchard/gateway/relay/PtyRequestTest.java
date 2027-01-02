package org.orchard.gateway.relay;

import org.orchard.gateway.acorn.protocol.FrameType;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/** What an exec opens on the daemon, decided by the requests a real SSH client sends. */
class PtyRequestTest {

    @TempDir
    private Path tempDir;

    private final AcornCommandTest.FakeAgent agent = new AcornCommandTest.FakeAgent();
    private SshServer gateway;
    private SshClient client;

    @BeforeEach
    void start() throws Exception {
        gateway = SshServer.setUpDefaultServer();
        gateway.setHost("127.0.0.1");
        gateway.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(tempDir.resolve("host-key")));
        gateway.setPasswordAuthenticator((user, password, session) -> true);
        gateway.setChannelFactories(List.of(new PtyAwareChannelSessionFactory()));
        gateway.setCommandFactory((channel, command) -> new AcornCommand(
                AcornCommandTest.route(agent.groveId), agent.registry, RelayCommand.Mode.EXEC, command));
        gateway.start();
        client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        client.start();
    }

    @AfterEach
    void stop() throws Exception {
        client.stop();
        gateway.stop(true);
    }

    @Test
    void environmentVariablesAloneDoNotGiveAPty() throws Exception {
        assertThat(open(channel -> {
            channel.setEnv(Environment.ENV_TERM, "xterm");
            channel.setEnv(Environment.ENV_COLUMNS, "100");
            channel.setEnv(Environment.ENV_LINES, "40");
        })).isEqualTo(FrameType.OPEN_EXEC);
    }

    @Test
    void aPtyRequestGivesAPty() throws Exception {
        assertThat(open(channel -> channel.setUsePty(true))).isEqualTo(FrameType.OPEN_SHELL);
    }

    private FrameType open(Consumer<ChannelExec> requests) throws Exception {
        try (ClientSession session = client.connect("u", "127.0.0.1", gateway.getPort())
                .verify(5_000).getSession()) {
            session.addPasswordIdentity("x");
            session.auth().verify(5_000);
            ChannelExec channel = session.createExecChannel("cat");
            requests.accept(channel);
            channel.open().verify(5_000);
            return agent.awaitOpen().type();
        }
    }
}
