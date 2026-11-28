package com.relay.protocol;

public enum FrameType {
    // 连接管理
    HELLO(1),        // agent -> server: {protocol, agentVersion}
    HELLO_OK(2),     // server -> agent: {protocol}
    PING(3),
    PONG(4),

    // API 转发（一个 id 一个流）
    REQ_START(10),   // server -> agent: {id, route, method, path, query, headers, hasBody, caller}
    REQ_BODY(11),    // server -> agent: {id} + payload
    REQ_END(12),     // server -> agent: {id}
    RESP_START(13),  // agent -> server: {id, status, headers, rewriteFrom, rewriteLocation, rewriteBody}
    RESP_BODY(14),   // agent -> server: {id} + payload
    RESP_END(15),    // agent -> server: {id}
    ERROR(16),       // 任一方向: {id, status, message}
    CANCEL(17),      // 任一方向: {id}
    WINDOW(18),      // 任一方向: {id, n} 流控授信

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
