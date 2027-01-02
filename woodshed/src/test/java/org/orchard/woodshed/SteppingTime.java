package org.orchard.woodshed;

import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.time.Duration;
import java.time.Instant;
import org.mockito.MockedStatic;

/**
 * Makes every {@code Instant.now()} on the calling thread one step later than the last, so that whatever is timed
 * appears to take that long. Other threads keep real time. Close to restore.
 */
public final class SteppingTime {

    private SteppingTime() {}

    public static MockedStatic<Instant> step(Duration step) {
        Instant[] now = {Instant.now()};
        MockedStatic<Instant> time = mockStatic(Instant.class, CALLS_REAL_METHODS);
        time.when(Instant::now).thenAnswer(call -> now[0] = now[0].plus(step));
        return time;
    }
}
