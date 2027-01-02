package org.orchard.woodshed.pull;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A single byte range; either end may be null, but not both. */
record ByteRange(Long first, Long last) {

    /** One range only: several would be answered as multipart, and anything else is not worth forwarding. */
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d{0,18})-(\\d{0,18})");

    /** Null if the header is absent or is not one well-formed range, in which case it is ignored. */
    static ByteRange parse(String header) {
        Matcher matcher = header == null ? null : RANGE.matcher(header);
        if (matcher == null || !matcher.matches()) {
            return null;
        }
        Long first = matcher.group(1).isEmpty() ? null : Long.valueOf(matcher.group(1));
        Long last = matcher.group(2).isEmpty() ? null : Long.valueOf(matcher.group(2));
        boolean empty = first == null && last == null;
        boolean reversed = first != null && last != null && first > last;
        return empty || reversed ? null : new ByteRange(first, last);
    }

    /** The first byte sent from a blob of {@code size} bytes; a suffix range counts back from the end. */
    long start(long size) {
        return first != null ? first : Math.max(0, size - last);
    }

    /** The byte after the last one sent from a blob of {@code size} bytes. */
    long end(long size) {
        return first != null && last != null ? Math.min(size, last + 1) : size;
    }

    /** Whether this asks for the whole blob, however long it is. */
    boolean isEverything() {
        return first != null && first == 0 && last == null;
    }

    String header() {
        return "bytes=" + (first == null ? "" : first) + "-" + (last == null ? "" : last);
    }
}
