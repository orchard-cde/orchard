package dev.orchard.gateway.acorn.protocol;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * One v1 acorn frame. Wire layout (unsigned, big-endian):
 * {@code magic[4] | ver u8 | type u8 | flags u8 | reserved u8 | stream_id u32 | payload_len u32 | payload}.
 */
public record Frame(FrameType type, int streamId, byte[] payload, int flags) {
    public static final String MAGIC = "ORC1";
    public static final int VERSION = 1;
    public static final int HEADER_LEN = 16;
    public static final int MAX_PAYLOAD = 1 << 20;
    public static final int INITIAL_WINDOW = 256 << 10;
    /**
     * Charged against the window for every {@code DATA} and {@code STDERR} frame on top of its payload
     * length, so that small frames cannot queue without bound. Provisional, pending the benchmark of the
     * limits. Must equal {@code protocol.FrameOverhead} in the agent (acorn/internal/protocol/frame.go).
     */
    public static final int FRAME_OVERHEAD = 64;

    public Frame(FrameType type, int streamId, byte[] payload) {
        this(type, streamId, payload, 0);
    }

    /** Reads exactly one frame from in, leaving subsequent bytes unread. */
    public static Frame read(InputStream in) throws IOException {
        byte[] header = in.readNBytes(HEADER_LEN);
        if (header.length == 0) {
            throw new EOFException("end of acorn frame stream");
        }
        if (header.length < HEADER_LEN) {
            throw new ProtocolException("truncated_header", header.length + " of " + HEADER_LEN + " bytes");
        }
        return decodeHeaderAndPayload(header, in::readNBytes);
    }

    /** Decodes exactly one frame from a complete wire byte array. */
    public static Frame decode(byte[] wire) throws ProtocolException {
        if (wire.length < HEADER_LEN) {
            throw new ProtocolException("truncated_header", wire.length + " of " + HEADER_LEN + " bytes");
        }
        byte[] header = Arrays.copyOfRange(wire, 0, HEADER_LEN);
        Frame frame;
        try {
            frame = decodeHeaderAndPayload(header, len -> {
                if (len > wire.length - HEADER_LEN) {
                    return new byte[0];
                }
                return Arrays.copyOfRange(wire, HEADER_LEN, HEADER_LEN + len);
            });
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        if (wire.length != HEADER_LEN + frame.payload.length) {
            throw new ProtocolException("trailing_bytes", (wire.length - HEADER_LEN - frame.payload.length) + " extra bytes");
        }
        return frame;
    }

    private static Frame decodeHeaderAndPayload(byte[] header, PayloadReader reader) throws IOException {
        String magic = new String(header, 0, 4, StandardCharsets.US_ASCII);
        if (!MAGIC.equals(magic)) {
            throw new ProtocolException("bad_magic", magic);
        }
        int version = header[4] & 0xff;
        if (version != VERSION) {
            throw new ProtocolException("unsupported_version", "version " + version);
        }
        FrameType type = FrameType.fromCode(header[5] & 0xff);
        int flags = header[6] & 0xff;
        int reserved = header[7] & 0xff;
        if (reserved != 0) {
            throw new ProtocolException("nonzero_reserved", "reserved " + reserved);
        }
        int streamId = u32(header, 8);
        int payloadLen = u32(header, 12);
        if (payloadLen < 0 || payloadLen > MAX_PAYLOAD) {
            throw new ProtocolException("payload_too_large", "payload_len " + payloadLen);
        }
        byte[] payload = reader.read(payloadLen);
        if (payload.length != payloadLen) {
            throw new ProtocolException("truncated_payload", "got " + payload.length + " of " + payloadLen + " bytes");
        }
        return new Frame(type, streamId, payload, flags);
    }

    @FunctionalInterface
    private interface PayloadReader {
        byte[] read(int len) throws IOException;
    }

    public void write(OutputStream out) throws IOException {
        if (payload.length > MAX_PAYLOAD) {
            throw new ProtocolException("payload_too_large", "payload_len " + payload.length);
        }
        byte[] header = new byte[HEADER_LEN];
        System.arraycopy(MAGIC.getBytes(StandardCharsets.US_ASCII), 0, header, 0, 4);
        header[4] = (byte) VERSION;
        header[5] = (byte) type.code();
        header[6] = (byte) flags;
        header[7] = 0;
        putU32(header, 8, streamId);
        putU32(header, 12, payload.length);
        out.write(header);
        out.write(payload);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Frame other)) return false;
        return streamId == other.streamId && flags == other.flags
                && type == other.type && Arrays.equals(payload, other.payload);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * (31 * type.hashCode() + streamId) + flags) + Arrays.hashCode(payload);
    }

    public byte[] encoded() throws ProtocolException {
        if (payload.length > MAX_PAYLOAD) {
            throw new ProtocolException("payload_too_large", "payload_len " + payload.length);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(HEADER_LEN + payload.length);
        try {
            write(out);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return out.toByteArray();
    }

    private static int u32(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    private static void putU32(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }
}
