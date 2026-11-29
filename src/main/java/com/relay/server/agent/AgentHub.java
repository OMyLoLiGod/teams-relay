package com.relay.server.agent;

import com.relay.protocol.Frame;
import com.relay.protocol.FrameHeader;
import com.relay.protocol.FrameType;
import com.relay.protocol.Protocol;
import com.relay.protocol.RouteSummary;
import com.relay.transport.RelayConnection;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.websocket.WebsocketInbound;
import reactor.netty.http.websocket.WebsocketOutbound;

import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单例 agent 的管理：同一时间只有一个活动会话。
 * 新连接认证通过后踢掉旧连接（处理 Mac 切网络后旧连接变成僵尸的情况）。
 */
@Slf4j
@Component
@Profile("server")
public class AgentHub {

    private final AtomicReference<AgentSession> active = new AtomicReference<>();
    private final Sinks.Many<HubEvent> events = Sinks.many().multicast().directBestEffort();

    @Getter
    private volatile FrameHeader lastAgentStatus;
    @Getter
    private volatile Instant lastAgentStatusAt;
    /** agent 最近一次上报的白名单摘要（断线后保留，页面上标明上报时间）。 */
    @Getter
    private volatile List<RouteSummary> agentRoutes;
    @Getter
    private volatile String agentRoutesSource;
    @Getter
    private volatile Instant agentRoutesAt;
    @Getter
    private volatile Instant lastDisconnectAt;
    @Getter
    private volatile String lastDisconnectReason;

    public Optional<AgentSession> active() {
        return Optional.ofNullable(active.get());
    }

    public Flux<HubEvent> events() {
        return events.asFlux();
    }

    /** AgentListener 在 mTLS + CN 校验通过后调用。 */
    public Mono<Void> attach(WebsocketInbound in, WebsocketOutbound out, String cn, String remote,
                             List<X509Certificate> chain) {
        RelayConnection conn = new RelayConnection("agent " + cn + "@" + remote);
        AgentSession session = new AgentSession(this, conn, cn, remote, chain);
        log.info("agent websocket opened: {} (waiting for HELLO)", session);
        return conn.run(in, out, session::onFrame)
                .doFinally(sig -> onClosed(session));
    }

    void onHello(AgentSession session, Frame f) {
        Integer protocol = f.header().getProtocol();
        if (!Objects.equals(protocol, Protocol.VERSION)) {
            log.error("agent {} speaks protocol {} but server speaks {}, closing", session, protocol, Protocol.VERSION);
            session.connection().close("protocol mismatch");
            return;
        }
        session.setAgentVersion(f.header().getAgentVersion());
        AgentSession old = active.getAndSet(session);
        if (old != null && old != session) {
            log.warn("new agent connection {} replaces old connection {}", session, old);
            old.connection().close("replaced by a newer connection");
        }
        session.connection().send(Frame.of(FrameType.HELLO_OK, new FrameHeader().setProtocol(Protocol.VERSION)));
        log.info("agent connected: {} version={}", session, session.getAgentVersion());
        emit(new HubEvent.Connected(session));
    }

    void onMessageAck(FrameHeader h) {
        emit(new HubEvent.MessageAck(h.getId(), Boolean.TRUE.equals(h.getOk()), h.getError()));
    }

    void onAgentStatus(FrameHeader h) {
        Instant now = Instant.now();
        if (h.getStuckFiles() != null) {
            lastAgentStatus = h;
            lastAgentStatusAt = now;
        }
        if (h.getRouteSummaries() != null) {
            agentRoutes = List.copyOf(h.getRouteSummaries());
            agentRoutesSource = h.getRoutesSource();
            agentRoutesAt = now;
        }
        if (h.getStuckFiles() != null && h.getStuckFiles() > 0) {
            log.warn("agent reports {} file(s) stuck in OneDrive outbox, oldest {}s — OneDrive sync or Power Automate flow may be down",
                    h.getStuckFiles(), h.getOldestStuckSeconds());
        }
    }

    private void onClosed(AgentSession session) {
        String reason = Optional.ofNullable(session.connection().getCloseReason()).orElse("closed");
        session.closeAllStreams("agent disconnected: " + reason);
        if (active.compareAndSet(session, null)) {
            log.warn("agent disconnected: {} ({})", session, reason);
            lastDisconnectAt = Instant.now();
            lastDisconnectReason = reason;
            emit(new HubEvent.Disconnected(session));
        } else {
            log.info("agent websocket closed: {} ({})", session, reason);
        }
    }

    private void emit(HubEvent e) {
        synchronized (events) {
            events.tryEmitNext(e);
        }
    }
}
