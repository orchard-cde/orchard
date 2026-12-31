package dev.orchard.gateway.relay;

import org.apache.sshd.common.channel.Channel;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.server.channel.ChannelSessionFactory;

/** Creates the {@code session} channels that {@link AcornCommand} can ask about a PTY. */
public class PtyAwareChannelSessionFactory extends ChannelSessionFactory {

    @Override
    public Channel createChannel(Session session) {
        return new PtyAwareChannelSession();
    }
}
