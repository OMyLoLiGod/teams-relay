package com.relay.agent.sink;

import com.relay.protocol.RelayMessage;
import reactor.core.publisher.Mono;

/** 消息出口。成功完成即视为送达（server 收到 ACK 后标记 DELIVERED）。 */
public interface MessageSink {

    Mono<Void> deliver(RelayMessage message);

    /** 出口健康状态，定期上报给 server；没有就返回 null。 */
    default OutboxStatus status() {
        return null;
    }

    record OutboxStatus(int stuckFiles, long oldestStuckSeconds) {
    }
}
