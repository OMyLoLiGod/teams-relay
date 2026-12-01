package com.relay.protocol;

public enum FrameType {
    // 连接管理
    HELLO(1),        // agent -> server: {protocol, agentVersion}
    HELLO_OK(2),     // server -> agent: {protocol}
    PING(3),
    PONG(4),

    // Teams 消息
    MSG(30),         // server -> agent: {id, msg}
    MSG_ACK(31),     // agent -> server: {id, ok, error}

    // agent 状态上报
    AGENT_STATUS(40); // agent -> server: {stuckFiles, oldestStuckSeconds}

    public final byte code;

    FrameType(int code) {
        this.code = (byte) code;
    }

    private static final FrameType[] BY_CODE = new FrameType[128];

    static {
        for (FrameType t : values()) {
            BY_CODE[t.code] = t;
        }
    }

    public static FrameType of(byte code) {
        FrameType t = (code >= 0 && code < BY_CODE.length) ? BY_CODE[code] : null;
        if (t == null) {
            throw new IllegalArgumentException("unknown frame type " + code);
        }
        return t;
    }
}
