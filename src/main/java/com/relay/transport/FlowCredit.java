package com.relay.transport;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * 发送方的流控额度。发送一个 BODY 块前先 {@link #acquire}，额度不够就等待对端的 WINDOW 帧 {@link #grant}。
 * 这样一个慢的流只会卡住自己，不会撑爆内存，也不会阻塞同一条 WebSocket 上的其他流。
 */
public final class FlowCredit {

    private record Waiter(long n, Sinks.One<Void> sink) {
    }

    private long available;
    private final ArrayDeque<Waiter> waiters = new ArrayDeque<>();
    private Throwable closed;

    public FlowCredit(long initial) {
        this.available = initial;
    }

    public Mono<Void> acquire(long n) {
        return Mono.defer(() -> {
            Sinks.One<Void> sink;
            synchronized (this) {
                if (closed != null) {
                    return Mono.error(closed);
                }
                if (waiters.isEmpty() && available >= n) {
                    available -= n;
                    return Mono.empty();
                }
                sink = Sinks.one();
                waiters.add(new Waiter(n, sink));
            }
            return sink.asMono();
        });
    }

    public void grant(long n) {
        List<Sinks.One<Void>> ready = new ArrayList<>();
        synchronized (this) {
            if (closed != null) {
                return;
            }
            available += n;
            while (!waiters.isEmpty() && available >= waiters.peekFirst().n()) {
                Waiter w = waiters.pollFirst();
                available -= w.n();
                ready.add(w.sink());
            }
        }
        ready.forEach(Sinks.One::tryEmitEmpty);
    }

    public void close(Throwable reason) {
        List<Sinks.One<Void>> pending;
        synchronized (this) {
            if (closed != null) {
                return;
            }
            closed = reason;
            pending = waiters.stream().map(Waiter::sink).toList();
            waiters.clear();
        }
        pending.forEach(s -> s.tryEmitError(reason));
    }
}
