package org.orchard.woodshed.support;

import java.io.IOException;
import java.io.OutputStream;

/** A client that discards what it is sent and counts it. */
public final class ByteCounter extends OutputStream {

    private final OutputStream discard = OutputStream.nullOutputStream();
    private long count;

    @Override
    public void write(int b) throws IOException {
        discard.write(b);
        count++;
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
        discard.write(bytes, offset, length);
        count += length;
    }

    public long count() {
        return count;
    }
}
