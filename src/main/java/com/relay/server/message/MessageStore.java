package com.relay.server.message;

import com.relay.server.message.StoredMessage.Status;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * 内存消息队列。server 重启后未送达的消息会丢失（这是有意的取舍：消息只是通知，可以丢）。
 * 所有方法加锁；消息量很小，不需要更复杂的并发结构。
 */
@Component
@Profile("server")
public class MessageStore {

    private static final Set<Status> TERMINAL = EnumSet.of(Status.DELIVERED, Status.FAILED, Status.EXPIRED);

    /** 按插入顺序（即创建时间）排列。 */
    private final Map<String, StoredMessage> messages = new LinkedHashMap<>();
    /** caller + idempotencyKey -> id */
    private final Map<String, String> idByKey = new HashMap<>();

    public record InsertResult(StoredMessage message, boolean duplicate) {
    }

    /** 带幂等键时：同一个 caller 的同一个 key 只会插入一次，重复请求返回已有的那条。 */
    public synchronized InsertResult insertIfAbsent(StoredMessage m) {
        if (m.idempotencyKey() != null) {
            String key = key(m.caller(), m.idempotencyKey());
            StoredMessage existing = Optional.ofNullable(idByKey.get(key)).map(messages::get).orElse(null);
            if (existing != null) {
                return new InsertResult(existing, true);
            }
            idByKey.put(key, m.id());
        }
        messages.put(m.id(), m);
        return new InsertResult(m, false);
    }

    public synchronized Optional<StoredMessage> findById(String id) {
        return Optional.ofNullable(messages.get(id));
    }

    /** 当前所有消息的快照（管理页面用），按创建时间排列。 */
    public synchronized List<StoredMessage> snapshot() {
        return new ArrayList<>(messages.values());
    }

    public synchronized long count(Status... statuses) {
        Set<Status> wanted = EnumSet.of(statuses[0], statuses);
        return messages.values().stream().filter(m -> wanted.contains(m.status())).count();
    }

    public synchronized Map<String, Long> countsByStatus() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (StoredMessage m : messages.values()) {
            counts.merge(m.status().name(), 1L, Long::sum);
        }
        return counts;
    }

    /**
     * 取出可以发送的消息并原子地标记为 INFLIGHT（attempts + 1），保证在途数量不超过 maxInflight。
     */
    public synchronized List<StoredMessage> claimBatch(long now, int maxInflight, long inflightUntil) {
        long inflight = count(Status.INFLIGHT);
        List<StoredMessage> claimed = new ArrayList<>();
        for (StoredMessage m : messages.values()) {
            if (inflight + claimed.size() >= maxInflight) {
                break;
            }
            if (m.status() == Status.QUEUED && m.nextAttemptAt() <= now) {
                claimed.add(m);
            }
        }
        List<StoredMessage> result = new ArrayList<>(claimed.size());
        for (StoredMessage m : claimed) {
            StoredMessage updated = m.toBuilder()
                    .status(Status.INFLIGHT).inflightUntil(inflightUntil).attempts(m.attempts() + 1).build();
            messages.put(m.id(), updated);
            result.add(updated);
        }
        return result;
    }

    /** ACK 成功。即使消息已因超时重新排队/过期，也以 agent 的确认为准。 */
    public synchronized void markDelivered(String id, long now) {
        update(id, m -> m.status() == Status.DELIVERED || m.status() == Status.FAILED ? m
                : m.toBuilder().status(Status.DELIVERED).deliveredAt(now).inflightUntil(null).lastError(null).build());
    }

    public synchronized void markRetry(String id, long nextAttemptAt, String error) {
        update(id, m -> m.status() != Status.INFLIGHT ? m
                : m.toBuilder().status(Status.QUEUED).nextAttemptAt(nextAttemptAt).inflightUntil(null)
                .lastError(truncate(error)).build());
    }

    public synchronized void markFailed(String id, String error) {
        update(id, m -> m.status() != Status.INFLIGHT ? m
                : m.toBuilder().status(Status.FAILED).inflightUntil(null).lastError(truncate(error)).build());
    }

    /** 连接切换时：所有在途消息立即重新排队（agent 侧按 id 去重）。 */
    public synchronized int requeueAllInflight() {
        return replaceAll(m -> m.status() == Status.INFLIGHT
                ? m.toBuilder().status(Status.QUEUED).inflightUntil(null).build() : m);
    }

    public synchronized int requeueStaleInflight(long now) {
        return replaceAll(m -> m.status() == Status.INFLIGHT && m.inflightUntil() != null && m.inflightUntil() < now
                ? m.toBuilder().status(Status.QUEUED).inflightUntil(null).lastError("ack timeout").build() : m);
    }

    public synchronized int expire(long createdBefore) {
        return replaceAll(m -> (m.status() == Status.QUEUED || m.status() == Status.INFLIGHT) && m.createdAt() < createdBefore
                ? m.toBuilder().status(Status.EXPIRED).inflightUntil(null).build() : m);
    }

    /** 删除已完结且早于 cutoff 的消息（只保留一段时间供 GET /api/messages/{id} 查询）。 */
    public synchronized int purge(long createdBefore) {
        int removed = 0;
        for (Iterator<StoredMessage> it = messages.values().iterator(); it.hasNext(); ) {
            StoredMessage m = it.next();
            if (TERMINAL.contains(m.status()) && m.createdAt() < createdBefore) {
                it.remove();
                if (m.idempotencyKey() != null) {
                    idByKey.remove(key(m.caller(), m.idempotencyKey()), m.id());
                }
                removed++;
            }
        }
        return removed;
    }

    private void update(String id, UnaryOperator<StoredMessage> fn) {
        messages.computeIfPresent(id, (k, m) -> fn.apply(m));
    }

    private int replaceAll(UnaryOperator<StoredMessage> fn) {
        int[] changed = {0};
        messages.replaceAll((k, m) -> {
            StoredMessage n = fn.apply(m);
            if (n != m) {
                changed[0]++;
            }
            return n;
        });
        return changed[0];
    }

    private static String key(String caller, String idempotencyKey) {
        return caller + '\u0000' + idempotencyKey;
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 1000 ? s.substring(0, 1000) : s;
    }
}
