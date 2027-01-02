package org.orchard.gateway.acorn;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.orchard.gateway.api.TrellisApiClient;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AcornEndpointTest {

    private final UUID groveId = UUID.randomUUID();
    private final FenceAgentVerifyClient fenceVerify = mock(FenceAgentVerifyClient.class);
    private final TrellisApiClient trellis = mock(TrellisApiClient.class);
    private final AcornEndpoint endpoint = new AcornEndpoint(mock(AcornRegistry.class), fenceVerify, trellis);

    private static String basic(UUID groveId, String secret) {
        return "Basic " + Base64.getEncoder()
                .encodeToString((groveId + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }

    private static int statusOf(Runnable action) {
        try {
            action.run();
            return 101;
        } catch (AcornEndpoint.AccessDenied denied) {
            return denied.status();
        }
    }

    @Test
    void validSecretAndAllowedGrove_authorizesWithTheHeadersGroveAndSecret() {
        when(fenceVerify.verify(groveId, "s3cret")).thenReturn(true);
        when(trellis.agentStatus(groveId)).thenReturn(TrellisApiClient.AgentStatus.ALLOWED);

        assertThat(statusOf(() -> endpoint.authorize(basic(groveId, "s3cret")))).isEqualTo(101);
        verify(fenceVerify).verify(groveId, "s3cret");
    }

    @Test
    void badSecret_is401() {
        when(fenceVerify.verify(groveId, "wrong")).thenReturn(false);

        assertThat(statusOf(() -> endpoint.authorize(basic(groveId, "wrong")))).isEqualTo(401);
        verifyNoInteractions(trellis);
    }

    @Test
    void fenceUnreachable_is503_neverAccepted() {
        when(fenceVerify.verify(groveId, "s3cret")).thenThrow(new IllegalStateException("fence down"));

        assertThat(statusOf(() -> endpoint.authorize(basic(groveId, "s3cret")))).isEqualTo(503);
    }

    @Test
    void rejectedGatewayToken_is503_andLoggedAsAnError() {
        when(fenceVerify.verify(groveId, "s3cret"))
                .thenThrow(new FenceAgentVerifyClient.GatewayTokenRejected(401));
        Logger logger = (Logger) LoggerFactory.getLogger(AcornEndpoint.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(statusOf(() -> endpoint.authorize(basic(groveId, "s3cret")))).isEqualTo(503);

            assertThat(appender.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getFormattedMessage()).contains("gateway token").doesNotContain("s3cret");
            });
        } finally {
            logger.detachAppender(appender);
        }
        verifyNoInteractions(trellis);
    }

    @Test
    void clearedGrove_is403() {
        when(fenceVerify.verify(groveId, "s3cret")).thenReturn(true);
        when(trellis.agentStatus(groveId)).thenReturn(TrellisApiClient.AgentStatus.CLEARED);

        assertThat(statusOf(() -> endpoint.authorize(basic(groveId, "s3cret")))).isEqualTo(403);
    }

    @Test
    void unknownGrove_is404() {
        when(fenceVerify.verify(groveId, "s3cret")).thenReturn(true);
        when(trellis.agentStatus(groveId)).thenReturn(TrellisApiClient.AgentStatus.UNKNOWN);

        assertThat(statusOf(() -> endpoint.authorize(basic(groveId, "s3cret")))).isEqualTo(404);
    }

    @Test
    void trellisUnreachable_is503() {
        when(fenceVerify.verify(groveId, "s3cret")).thenReturn(true);
        when(trellis.agentStatus(groveId)).thenThrow(new IllegalStateException("trellis down"));

        assertThat(statusOf(() -> endpoint.authorize(basic(groveId, "s3cret")))).isEqualTo(503);
    }

    @Test
    void malformedAuthorization_is401WithoutAskingFence() {
        assertThat(statusOf(() -> endpoint.authorize(null))).isEqualTo(401);
        assertThat(statusOf(() -> endpoint.authorize("Bearer abc"))).isEqualTo(401);
        assertThat(statusOf(() -> endpoint.authorize("Basic !!!"))).isEqualTo(401);
        assertThat(statusOf(() -> endpoint.authorize("Basic "
                + Base64.getEncoder().encodeToString("nocolon".getBytes(StandardCharsets.UTF_8))))).isEqualTo(401);
        assertThat(statusOf(() -> endpoint.authorize(basic(UUID.randomUUID(), "")))).isEqualTo(401);
        assertThat(statusOf(() -> endpoint.authorize("Basic "
                + Base64.getEncoder().encodeToString("not-a-uuid:s3cret".getBytes(StandardCharsets.UTF_8))))).isEqualTo(401);

        assertThatThrownBy(() -> endpoint.authorize(null))
                .isInstanceOf(AcornEndpoint.AccessDenied.class);
        verifyNoInteractions(fenceVerify);
    }
}
