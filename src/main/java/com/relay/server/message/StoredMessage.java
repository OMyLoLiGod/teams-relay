package com.relay.server.message;

import lombok.Builder;

@Builder(toBuilder = true)
public record StoredMessage(
        String id,
        String caller,
        String idempotencyKey,
        String target,
        String payload,
        Status status,
        int attempts,
        long createdAt,
        long nextAttemptAt,
        Long inflightUntil,
        Long deliveredAt,
        String lastError) {

    public enum Status {
        /** 等待发给 agent。 */
        QUEUED,
        /** 已发给 agent，等待 ACK。 */
        INFLIGHT,
        /** agent 已写入 OneDrive / 已调用 webhook。 */
        DELIVERED,
        /** 重试次数用尽。 */
        FAILED,
        /** 超过 TTL 仍未送达。 */
        EXPIRED
    }
}
