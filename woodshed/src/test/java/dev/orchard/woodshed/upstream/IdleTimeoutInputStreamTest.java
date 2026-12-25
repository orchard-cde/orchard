package dev.orchard.woodshed.upstream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class IdleTimeoutInputStreamTest {

    @Test
    void closeThatEndsTheBlockedReadCleanly_isStillATimeout() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        InputStream endsOnClose = new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    closed.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                return -1;
            }

            @Override
            public void close() {
                closed.countDown();
            }
        };

        try (ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor()) {
            InputStream body = new IdleTimeoutInputStream(endsOnClose, Duration.ofMillis(100), timer);

            assertThatThrownBy(body::read).isInstanceOf(HttpTimeoutException.class);
        }
    }
}
