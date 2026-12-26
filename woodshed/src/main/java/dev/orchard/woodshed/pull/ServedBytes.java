package dev.orchard.woodshed.pull;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** {@code woodshed.bytes.served}: body bytes written to clients, by where they came from. */
@Component
public class ServedBytes {

    private final MeterRegistry meters;

    public ServedBytes(MeterRegistry meters) {
        this.meters = meters;
    }

    /** {@code upstream} must be a configured name, which keeps the number of tag values bounded. */
    public void add(boolean cached, String upstream, long bytes) {
        meters.counter("woodshed.bytes.served", "source", cached ? "cache" : "upstream", "upstream", upstream)
                .increment(bytes);
    }
}
