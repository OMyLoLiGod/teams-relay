package com.relay.transport;

import com.relay.protocol.Protocol;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.function.LongConsumer;

/**
 * 接收方的 body 缓冲。收到的 BODY 块先进缓冲，下游真正取走后才回送 WINDOW 授信，
 * 所以缓冲大小被对端的发送窗口天然限制在 {@link Protocol#WINDOW_BYTES} 左右。
 */
public final class InboundBody {

    private final Sinks.Many<byte[]> sink = Sinks.many().unicast().onBackpressureBuffer();
    private final LongConsumer grant;
    private final Object grantLock = new Object();
    private long consumedNotGranted;

    public InboundBody(LongConsumer grant) {
        this.grant = grant;
    }

    public synchronized void push(byte[] chunk) {
        sink.tryEmitNext(chunk);
    }

    public synchronized void complete() {
        sink.tryEmitComplete();
    }

    public synchronized void fail(Throwable t) {
        sink.tryEmitError(t);
    }

    /** 只能订阅一次。 */
    public Flux<byte[]> flux() {
        return sink.asFlux().doOnNext(b -> consumed(b.length));
    }

    private void consumed(int n) {
        long toGrant = 0;
        synchronized (grantLock) {
            consumedNotGranted += n;
            if (consumedNotGranted >= Protocol.GRANT_THRESHOLD) {
                toGrant = consumedNotGranted;
                consumedNotGranted = 0;
            }
        }
        if (toGrant > 0) {
            grant.accept(toGrant);
        }
    }
}
