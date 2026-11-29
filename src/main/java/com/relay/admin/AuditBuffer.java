package com.relay.admin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * 最近的转发审计事件（内存环形缓冲，重启清空），供管理页面查看。
 * 完整的审计记录仍然在日志 relay.audit 里。只记路径，不记查询串（可能含凭证）。
 */
@Component
public class AuditBuffer {

    /**
     * @param outcome OK / FAIL / DENY / ABORT / CANCELLED / UNAUTHORIZED
     */
    public record Event(long seq, Instant at, String outcome, String caller, String route, String method, String path,
                        Integer status, Long bytes, Long ms, String error, String reason) {
    }

    private final Event[] ring;
    private long seq;

    public AuditBuffer(@Value("${relay.admin.audit-buffer:2000}") int size) {
        this.ring = new Event[Math.max(100, size)];
    }

    public synchronized void add(String outcome, String caller, String route, String method, String path,
                                 Integer status, Long bytes, Long ms, String error, String reason) {
        seq++;
        ring[(int) (seq % ring.length)] = new Event(seq, Instant.now(), outcome, caller, route, method,
                clip(stripQuery(path), 300), status, bytes, ms, error, clip(reason, 500));
    }

    private static String stripQuery(String path) {
        if (path == null) {
            return null;
        }
        int q = path.indexOf('?');
        return q >= 0 ? path.substring(0, q) : path;
    }

    /** 最新的在前。 */
    public synchronized List<Event> recent(int limit, Predicate<Event> filter) {
        List<Event> out = new ArrayList<>();
        for (long i = seq; i > 0 && i > seq - ring.length && out.size() < limit; i--) {
            Event e = ring[(int) (i % ring.length)];
            if (e != null && filter.test(e)) {
                out.add(e);
            }
        }
        return out;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
