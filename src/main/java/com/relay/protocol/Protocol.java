package com.relay.protocol;

import java.time.Duration;

/** 两端共享的协议常量。修改任何一个都需要两端同时升级，并提升 {@link #VERSION}。 */
public final class Protocol {

    /** 协议版本：HELLO 时校验，不一致直接断开。 */
    public static final int VERSION = 1;

    /** 单个 BODY 帧的最大负载。 */
    public static final int CHUNK_BYTES = 64 * 1024;

    /** 每个流、每个方向的流控窗口：发送方最多领先接收方这么多字节。 */
    public static final long WINDOW_BYTES = 1024 * 1024;

    /** 接收方累计消费超过该值才回送一次 WINDOW。必须 <= WINDOW_BYTES - CHUNK_BYTES，否则可能死锁。 */
    public static final long GRANT_THRESHOLD = WINDOW_BYTES / 4;

    /** WebSocket 单帧上限（BODY 负载 + 头部 JSON）。 */
    public static final int MAX_FRAME_BYTES = 1024 * 1024;

    public static final Duration PING_INTERVAL = Duration.ofSeconds(20);
    public static final Duration IDLE_TIMEOUT = Duration.ofSeconds(60);

    /** 调用方访问 server 时携带的令牌头，转发前会被剥离。 */
    public static final String CALLER_TOKEN_HEADER = "X-Relay-Token";

    private Protocol() {
    }
}
