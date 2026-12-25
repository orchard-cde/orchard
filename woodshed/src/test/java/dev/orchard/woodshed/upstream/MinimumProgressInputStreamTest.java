package dev.orchard.woodshed.upstream;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MinimumProgressInputStreamTest {

    private static final int REQUIRED = 64 * 1024;

    private Instant now = Instant.EPOCH;

    private final Clock clock = new Clock() {
        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    };

    private record Chunk(int seconds, int bytes) {
    }

    @Test
    void exactlyTheRequiredBytesPerWindow_passes() throws Exception {
        var in = stream(OptionalLong.empty(), REQUIRED, new Chunk(30, REQUIRED / 2), new Chunk(30, REQUIRED / 2),
                new Chunk(30, REQUIRED / 2), new Chunk(30, REQUIRED / 2));

        assertThat(in.readAllBytes()).hasSize(2 * REQUIRED);
    }

    @Test
    void oneByteShort_failsWhenTheWindowIsFull() throws Exception {
        var in = stream(OptionalLong.empty(), REQUIRED, new Chunk(30, REQUIRED / 2), new Chunk(30, REQUIRED / 2 - 1));

        assertThat(in.read(new byte[REQUIRED])).isEqualTo(REQUIRED / 2);
        assertThatThrownBy(() -> in.read(new byte[REQUIRED])).isInstanceOf(HttpTimeoutException.class);
    }

    @Test
    void anEarlyBurst_doesNotPayForALaterWindow() throws Exception {
        var in = stream(OptionalLong.empty(), REQUIRED, new Chunk(1, 10 * REQUIRED), new Chunk(29, 1),
                new Chunk(29, 1), new Chunk(2, 1));

        in.read(new byte[10 * REQUIRED]);
        in.read(new byte[1]);
        in.read(new byte[1]);
        assertThatThrownBy(() -> in.read(new byte[1])).isInstanceOf(HttpTimeoutException.class);
    }

    @Test
    void allThatRemains_isEnough() throws Exception {
        var in = stream(OptionalLong.of(100), REQUIRED, new Chunk(30, 50), new Chunk(29, 49), new Chunk(30, 1));

        assertThat(in.readAllBytes()).hasSize(100);
    }

    @Test
    void timeBetweenReads_isNotCounted() throws Exception {
        var in = stream(OptionalLong.empty(), REQUIRED, new Chunk(1, 1), new Chunk(1, 1));

        in.read(new byte[1]);
        now = now.plus(Duration.ofHours(1));

        assertThat(in.read(new byte[1])).isEqualTo(1);
    }

    @Test
    void unreachableRequirement_limitsTheWholeBody() throws Exception {
        var in = stream(OptionalLong.empty(), Long.MAX_VALUE, new Chunk(30, REQUIRED), new Chunk(30, REQUIRED));

        in.read(new byte[REQUIRED]);
        assertThatThrownBy(() -> in.read(new byte[REQUIRED])).isInstanceOf(HttpTimeoutException.class);
    }

    /** Each read advances the clock and delivers one chunk. */
    private InputStream stream(OptionalLong length, long required, Chunk... chunks) {
        Deque<Chunk> script = new ArrayDeque<>(List.of(chunks));
        InputStream source = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("not used");
            }

            @Override
            public int read(byte[] buffer, int offset, int count) {
                Chunk chunk = script.poll();
                if (chunk == null) {
                    return -1;
                }
                now = now.plusSeconds(chunk.seconds());
                return chunk.bytes();
            }
        };
        return new MinimumProgressInputStream(source, clock, required, length);
    }
}
