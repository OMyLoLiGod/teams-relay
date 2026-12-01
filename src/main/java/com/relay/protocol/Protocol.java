package com.relay.protocol;

import java.time.Duration;

/** 两端共享的协议常量。修改任何一个都需要两端同时升级，并提升 {@link #VERSION}。 */
public final class Protocol {

    /** 协议版本：HELLO 时校验，不一致直接断开。 */
    public static final int VERSION = 1;

    /** WebSocket 单帧上限（头部 JSON，里面带着整条消息）。 */
    public static final int MAX_FRAME_BYTES = 1024 * 1024;

    public static final Duration PING_INTERVAL = Duration.ofSeconds(20);
    public static final Duration IDLE_TIMEOUT = Duration.ofSeconds(60);

    /** 调用方访问 server 时携带的令牌头。 */
    public static final String CALLER_TOKEN_HEADER = "X-Relay-Token";

    private Protocol() {
    }
}
