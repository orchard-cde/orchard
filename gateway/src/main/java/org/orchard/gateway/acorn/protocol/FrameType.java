package org.orchard.gateway.acorn.protocol;

public enum FrameType {
    HELLO(1),
    HELLO_OK(2),
    ERROR(3),
    OPEN_SHELL(4),
    OPEN_EXEC(5),
    OPEN_SFTP(6),
    OPEN_TCP(7),
    OPEN_OK(8),
    OPEN_ERR(9),
    DATA(10),
    STDERR(11),
    WINCH(12),
    SIGNAL(13),
    EXIT(14),
    CLOSE_WRITE(15),
    CLOSE_READ(16),
    CLOSE(17),
    STREAM_ERR(18),
    WINDOW(19);

    private final int code;

    FrameType(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static FrameType fromCode(int code) throws ProtocolException {
        for (FrameType type : values()) {
            if (type.code == code) {
                return type;
            }
        }
        throw new ProtocolException("unknown_type", "type " + code);
    }
}
