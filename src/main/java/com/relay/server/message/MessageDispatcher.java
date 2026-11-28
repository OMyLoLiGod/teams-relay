package com.relay.server.message;

import com.relay.protocol.Frame;
import com.relay.protocol.FrameCodec;
import com.relay.protocol.FrameHeader;
import com.relay.protocol.FrameType;
import com.relay.protocol.RelayMessage;
import com.relay.server.ServerProperties;
import com.relay.server.agent.AgentHub;
import com.relay.server.agent.AgentSession;
import com.relay.server.agent.HubEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;

/**
 * 把队列里的消息推给 agent，并处理 ACK：
 * <ul>
 *   <li>成功 -> DELIVERED；失败 -> 指数退避重试，次数用尽 -> FAILED；</li>
 *   <li>ACK 超时 / 连接切换 -> 重新排队（agent 按消息 id 去重）；</li>
 *   <li>超过 TTL -> EXPIRED；完结的消息保留 retention 后删除。</li>
 * </ul>
 * 所有处理都在一个单线程调度器上串行执行。
 */
@Slf4j
@Component
@Profile("server")
@RequiredArgsConstructor
public class MessageDispatcher implements SmartLifecycle {

    private static final Duration TICK = Duration.ofSeconds(5);
    private static final Duration BASE_BACKOFF = Duration.ofSeconds(30);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(10);

    private final MessageStore store;
    private final AgentHub hub;
    private final ServerProperties props;

    private final Sinks.Many<Long> triggers = Sinks.many().multicast().directBestEffort();
    private final Scheduler worker = Schedulers.newSingle("relay-dispatcher");
    private volatile Disposable.Composite running;

    public void trigger() {
        synchronized (triggers) {
            triggers.tryEmitNext(System.currentTimeMillis());
        }
    }

    @Override
    public void start() {
        Disposable.Composite d = Disposables.composite();
        d.add(hub.events().publishOn(worker).subscribe(this::safeOnHubEvent));
        d.add(Flux.merge(Flux.interval(Duration.ZERO, TICK), triggers.asFlux())
                .onBackpressureDrop()
                .publishOn(worker, 1)
                .subscribe(t -> safeCycle()));
        running = d;
    }

    private void safeOnHubEvent(HubEvent e) {
        try {
            switch (e) {
                case HubEvent.Connected c -> {
                    int n = store.requeueAllInflight();
                    if (n > 0) {
                        log.info("requeued {} in-flight message(s) after agent connected", n);
                    }
                    trigger();
                }
                case HubEvent.Disconnected d -> store.requeueAllInflight();
                case HubEvent.MessageAck a -> onAck(a);
            }
        } catch (RuntimeException ex) {
            log.error("hub event handling failed: {}", e, ex);
        }
    }

    private void onAck(HubEvent.MessageAck ack) {
        long now = System.currentTimeMillis();
        if (ack.ok()) {
            store.markDelivered(ack.id(), now);
            log.info("message delivered id={}", ack.id());
            trigger();
            return;
        }
        store.findById(ack.id()).ifPresent(m -> {
            if (m.attempts() >= props.getMessages().getMaxAttempts()) {
                log.error("message FAILED after {} attempts id={} error={}", m.attempts(), m.id(), ack.error());
                store.markFailed(m.id(), ack.error());
            } else {
                Duration backoff = backoff(m.attempts());
                log.warn("message delivery failed id={} attempt={} retry in {}s error={}",
                        m.id(), m.attempts(), backoff.toSeconds(), ack.error());
                store.markRetry(m.id(), now + backoff.toMillis(), ack.error());
            }
        });
    }

    static Duration backoff(int attempts) {
        long factor = 1L << Math.min(Math.max(attempts - 1, 0), 10);
        Duration d = BASE_BACKOFF.multipliedBy(factor);
        return d.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : d;
    }

    private void safeCycle() {
        try {
            cycle();
        } catch (RuntimeException e) {
            log.error("dispatch cycle failed", e);
        }
    }

    private void cycle() {
        long now = System.currentTimeMillis();
        ServerProperties.Messages cfg = props.getMessages();

        int expired = store.expire(now - cfg.getTtl().toMillis());
        if (expired > 0) {
            log.warn("{} message(s) EXPIRED (not delivered within {})", expired, cfg.getTtl());
        }
        int stale = store.requeueStaleInflight(now);
        if (stale > 0) {
            log.warn("{} message(s) requeued after ack timeout", stale);
        }
        store.purge(now - cfg.getRetention().toMillis());

        AgentSession session = hub.active().orElse(null);
        if (session == null) {
            return;
        }
        List<StoredMessage> batch = store.claimBatch(now, cfg.getMaxInflight(), now + cfg.getAckTimeout().toMillis());
        for (StoredMessage m : batch) {
            RelayMessage msg = FrameCodec.JSON.readValue(m.payload(), RelayMessage.class);
            session.connection().send(Frame.of(FrameType.MSG, FrameHeader.id(m.id()).setMsg(msg)));
            log.debug("sent message id={} to agent (attempt {})", m.id(), m.attempts());
        }
    }

    @Override
    public void stop() {
        if (running != null) {
            running.dispose();
            running = null;
        }
        worker.dispose();
    }

    @Override
    public boolean isRunning() {
        return running != null;
    }
}
