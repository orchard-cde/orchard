package dev.orchard.gateway.acorn.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Typed v1 frame payloads. Encoding is big-endian: every integer is a u32;
 * strings and bytes have a u32 length prefix; string maps have a u32 entry
 * count followed by key/value strings with strictly ascending UTF-8 key bytes.
 * Fields appear in record order and no trailing bytes are allowed.
 */
public final class Messages {
    public static final int MAX_STRING = 64 << 10;
    public static final int MAX_MAP_ENTRIES = 1024;
    public static final long CODE_UNSUPPORTED_VERSION = 1;
    public static final long CODE_PROTOCOL = 2;
    public static final long CODE_UNSUPPORTED = 3;

    private Messages() {}

    public sealed interface Message permits Hello, HelloOk, SessionError, OpenShell, OpenExec,
            OpenSftp, OpenTcp, OpenOk, OpenErr, Winch, Signal, Exit, StreamErr, Window {
        FrameType type();
        byte[] encode();
    }

    public record Hello(long version, String gatewayBuild) implements Message {
        @Override public FrameType type() { return FrameType.HELLO; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.u32(version);
            e.string(gatewayBuild);
            return e.done();
        }
    }

    public record HelloOk(long version, String agentVersion, String os, String arch, long capabilities) implements Message {
        @Override public FrameType type() { return FrameType.HELLO_OK; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.u32(version);
            e.string(agentVersion);
            e.string(os);
            e.string(arch);
            e.u32(capabilities);
            return e.done();
        }
    }

    public record SessionError(long code, String message) implements Message {
        @Override public FrameType type() { return FrameType.ERROR; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.u32(code);
            e.string(message);
            return e.done();
        }
    }

    /** A PTY stream; an empty {@code command} means the login shell. */
    public record OpenShell(long cols, long rows, String term, Map<String, String> env,
                            String cwd, String userHint, byte[] ptyModes, String command) implements Message {
        @Override public FrameType type() { return FrameType.OPEN_SHELL; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.u32(cols);
            e.u32(rows);
            e.string(term);
            e.stringMap(env);
            e.string(cwd);
            e.string(userHint);
            e.bytes(ptyModes);
            e.string(command);
            return e.done();
        }
    }

    public record OpenExec(String command, Map<String, String> env, String cwd) implements Message {
        @Override public FrameType type() { return FrameType.OPEN_EXEC; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.string(command);
            e.stringMap(env);
            e.string(cwd);
            return e.done();
        }
    }

    public record OpenSftp() implements Message {
        @Override public FrameType type() { return FrameType.OPEN_SFTP; }
        @Override public byte[] encode() { return new byte[0]; }
    }

    public record OpenTcp(String host, long port) implements Message {
        @Override public FrameType type() { return FrameType.OPEN_TCP; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.string(host);
            e.u32(port);
            return e.done();
        }
    }

    public record OpenOk() implements Message {
        @Override public FrameType type() { return FrameType.OPEN_OK; }
        @Override public byte[] encode() { return new byte[0]; }
    }

    public record OpenErr(long code, String message) implements Message {
        @Override public FrameType type() { return FrameType.OPEN_ERR; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.u32(code);
            e.string(message);
            return e.done();
        }
    }

    public record Winch(long cols, long rows) implements Message {
        @Override public FrameType type() { return FrameType.WINCH; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.u32(cols);
            e.u32(rows);
            return e.done();
        }
    }

    public record Signal(String name) implements Message {
        @Override public FrameType type() { return FrameType.SIGNAL; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.string(name);
            return e.done();
        }
    }

    public record Exit(long status) implements Message {
        @Override public FrameType type() { return FrameType.EXIT; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.u32(status);
            return e.done();
        }
    }

    public record StreamErr(long code, String message) implements Message {
        @Override public FrameType type() { return FrameType.STREAM_ERR; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.u32(code);
            e.string(message);
            return e.done();
        }
    }

    public record Window(long budget) implements Message {
        @Override public FrameType type() { return FrameType.WINDOW; }
        @Override public byte[] encode() {
            Encoder e = new Encoder();
            e.u32(budget);
            return e.done();
        }
    }

    /** Decodes a frame payload according to its frame type. */
    public static Message decode(FrameType type, byte[] payload) throws ProtocolException {
        if (payload.length > Frame.MAX_PAYLOAD) {
            throw new ProtocolException("payload_too_large", "payload length " + payload.length);
        }
        Decoder d = new Decoder(payload);
        Message m = switch (type) {
            case HELLO -> new Hello(d.u32(), d.string());
            case HELLO_OK -> new HelloOk(d.u32(), d.string(), d.string(), d.string(), d.u32());
            case ERROR -> new SessionError(d.u32(), d.string());
            case OPEN_SHELL -> new OpenShell(d.u32(), d.u32(), d.string(), d.stringMap(),
                    d.string(), d.string(), d.bytes(), d.string());
            case OPEN_EXEC -> new OpenExec(d.string(), d.stringMap(), d.string());
            case OPEN_SFTP -> new OpenSftp();
            case OPEN_TCP -> new OpenTcp(d.string(), d.u32());
            case OPEN_OK -> new OpenOk();
            case OPEN_ERR -> new OpenErr(d.u32(), d.string());
            case WINCH -> new Winch(d.u32(), d.u32());
            case SIGNAL -> new Signal(d.string());
            case EXIT -> new Exit(d.u32());
            case STREAM_ERR -> new StreamErr(d.u32(), d.string());
            case WINDOW -> new Window(d.u32());
            case DATA, STDERR, CLOSE_WRITE, CLOSE_READ, CLOSE -> null;
        };
        if (d.pos != payload.length) {
            throw new ProtocolException("trailing_data", (payload.length - d.pos) + " extra bytes");
        }
        return m;
    }

    private static final class Encoder {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        void u32(long v) {
            if (v < 0 || v > 0xffffffffL) {
                throw new ProtocolException("field_out_of_range", "u32 " + v);
            }
            out.write((int) (v >>> 24) & 0xff);
            out.write((int) (v >>> 16) & 0xff);
            out.write((int) (v >>> 8) & 0xff);
            out.write((int) v & 0xff);
        }

        void bytes(byte[] v) {
            if (v.length > MAX_STRING) {
                throw new ProtocolException("field_too_large", "bytes length " + v.length);
            }
            u32(v.length);
            out.writeBytes(v);
        }

        void string(String v) {
            byte[] encoded = v.getBytes(StandardCharsets.UTF_8);
            bytes(encoded);
        }

        void stringMap(Map<String, String> v) {
            if (v.size() > MAX_MAP_ENTRIES) {
                throw new ProtocolException("too_many_entries", "map size " + v.size());
            }
            List<Map.Entry<String, String>> entries = new ArrayList<>(v.entrySet());
            entries.sort(Comparator.comparing(e -> e.getKey().getBytes(StandardCharsets.UTF_8), Messages::compareUnsigned));
            u32(entries.size());
            for (Map.Entry<String, String> entry : entries) {
                string(entry.getKey());
                string(entry.getValue());
            }
        }

        byte[] done() {
            if (out.size() > Frame.MAX_PAYLOAD) {
                throw new ProtocolException("payload_too_large", "payload length " + out.size());
            }
            return out.toByteArray();
        }
    }

    private static final class Decoder {
        private final byte[] buf;
        private int pos;

        Decoder(byte[] buf) {
            this.buf = buf;
        }

        private byte[] take(int n) {
            if (n > buf.length - pos) {
                throw new ProtocolException("truncated_message", "need " + n + " bytes, have " + (buf.length - pos));
            }
            byte[] v = Arrays.copyOfRange(buf, pos, pos + n);
            pos += n;
            return v;
        }

        long u32() {
            byte[] v = take(4);
            return ((v[0] & 0xffL) << 24) | ((v[1] & 0xffL) << 16)
                    | ((v[2] & 0xffL) << 8) | (v[3] & 0xffL);
        }

        byte[] bytes() {
            long n = u32();
            if (n > MAX_STRING) {
                throw new ProtocolException("field_too_large", "field length " + n);
            }
            return take((int) n);
        }

        String string() {
            byte[] v = bytes();
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(v)).toString();
            } catch (CharacterCodingException e) {
                throw new ProtocolException("invalid_utf8", "string is not valid UTF-8");
            }
        }

        Map<String, String> stringMap() {
            long count = u32();
            if (count > MAX_MAP_ENTRIES) {
                throw new ProtocolException("too_many_entries", "map entries " + count);
            }
            Map<String, String> map = new LinkedHashMap<>();
            String previous = null;
            for (long i = 0; i < count; i++) {
                String key = string();
                String value = string();
                if (previous != null && compareUnsigned(key.getBytes(StandardCharsets.UTF_8),
                        previous.getBytes(StandardCharsets.UTF_8)) <= 0) {
                    throw new ProtocolException("unsorted_map", "key " + key + " after " + previous);
                }
                map.put(key, value);
                previous = key;
            }
            return map;
        }
    }

    private static int compareUnsigned(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int diff = (a[i] & 0xff) - (b[i] & 0xff);
            if (diff != 0) {
                return diff;
            }
        }
        return a.length - b.length;
    }
}
