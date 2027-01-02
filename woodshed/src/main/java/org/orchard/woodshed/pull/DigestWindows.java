package org.orchard.woodshed.pull;

import org.orchard.woodshed.store.Digest;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Digests refused until a time. Expired windows are forgotten by {@link #expire}; the cap, if any, is LRU. */
final class DigestWindows {

    private final Map<Digest, Instant> until;

    /** @param maxEntries the digests remembered; the least recently used is forgotten past this */
    DigestWindows(int maxEntries) {
        this.until = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Digest, Instant> eldest) {
                return size() > maxEntries;
            }
        });
    }

    boolean isOpen(Digest digest, Instant now) {
        Instant expiry = until.get(digest);
        return expiry != null && now.isBefore(expiry);
    }

    void open(Digest digest, Instant expiry) {
        until.put(digest, expiry);
    }

    /** Forgets every window that has passed by {@code now}. */
    void expire(Instant now) {
        until.values().removeIf(expiry -> !now.isBefore(expiry));
    }
}
