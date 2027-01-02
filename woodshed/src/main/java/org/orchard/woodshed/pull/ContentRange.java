package org.orchard.woodshed.pull;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What a Content-Range header says was sent; {@code total} is null for "*". */
record ContentRange(long first, long last, Long total) {

    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d{1,18})-(\\d{1,18})/(\\d{1,18}|\\*)");

    /** Null unless the header is a well-formed, self-consistent Content-Range. */
    static ContentRange parse(String header) {
        Matcher matcher = CONTENT_RANGE.matcher(header);
        if (!matcher.matches()) {
            return null;
        }
        long first = Long.parseLong(matcher.group(1));
        long last = Long.parseLong(matcher.group(2));
        Long total = matcher.group(3).equals("*") ? null : Long.valueOf(matcher.group(3));
        boolean inside = total == null || last < total;
        return first <= last && inside ? new ContentRange(first, last, total) : null;
    }

    /** Whether the header shows that the response is the whole blob. */
    boolean isWhole() {
        return total != null && first == 0 && last + 1 == total;
    }

    /** Whether the header shows that bytes of the blob are missing from the response. */
    boolean isPart() {
        return !isWhole() && (first > 0 || total != null);
    }
}
