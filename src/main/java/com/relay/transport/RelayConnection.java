package com.relay.transport;

import com.relay.protocol.Frame;
import com.relay.protocol.FrameCodec;
import com.relay.protocol.FrameType;
import com.relay.protocol.Protocol;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.websocket.WebsocketInbound;
import reactor.netty.http.websocket.WebsocketOutbound;

import java.util.function.Consumer;

/**
 * 一条 WebSocket 连接（server 和 agent 两端共用）。
 * <ul>
 *   <li>控制帧（PING/WINDOW/ACK/CANCEL...）走独立的优先通道，不会被大流量 body 卡住；</li>
 *   <li>每个请求/响应流是一个 Publisher，多个流在同一连接上交错发送；</li>
 *   <li>应用层心跳：每 20s PING，60s 没收到任何帧就断开（检测僵尸连接）。</li>
 * </ul>
 */
@Slf4j
public class RelayConnection {

    @Getter
    private final String name;
    private final Sinks.Many<Frame> control = Sinks.many().unicast().onBackpressureBuffer();
    private final Sinks.Many<Publisher<Frame>> streams = Sinks.many().unicast().onBackpressureBuffer();
    private final Sinks.Empty<Void> closed = Sinks.empty();
    private volatile long lastSeenNanos = System.nanoTime();
    @Getter
    private volatile String closeReason;

    public RelayConnection(String name) {
        this.name = name;
    }

    public void send(Frame frame) {
        synchronized (control) {
            control.tryEmitNext(frame);
        }
    }

    public void sendStream(Publisher<Frame> stream) {
        synchronized (streams) {
            streams.tryEmitNext(stream);
        }
    }

    public void close(String reason) {
        synchronized (closed) {
            if (closeReason == null) {
                closeReason = reason;
            }
            closed.tryEmitEmpty();
        }
    }

    public boolean isClosed() {
        return closeReason != null;
    }

    /**
     * 运行这条连接直到任一方关闭。返回的 Mono 交给 reactor-netty 的 websocket handler。
     */
    public Mono<Void> run(WebsocketInbound in, WebsocketOutbound out, Consumer<Frame> onFrame) {
        Flux<WebSocketFrame> outbound = Flux.merge(
                        control.asFlux(),
                        streams.asFlux().flatMap(p -> p, 4096, 2))
                .map(FrameCodec::encode);

        Mono<Void> send = out.sendObject(outbound).then();

        Mono<Void> receive = in.aggregateFrames(Protocol.MAX_FRAME_BYTES)
                .receiveFrames()
                .filter(BinaryWebSocketFrame.class::isInstance)
                .map(f -> FrameCodec.decode(f.content()))
                .doOnNext(f -> {
                    lastSeenNanos = System.nanoTime();
                    if (f.type() == FrameType.PING) {
                        send(Frame.of(FrameType.PONG));
                        return;
                    }
                    if (f.type() == FrameType.PONG) {
                        return;
                    }
                    try {
                        onFrame.accept(f);
                    } catch (RuntimeException e) {
                        log.error("[{}] error handling {} frame id={}", name, f.type(), f.id(), e);
                    }
                })
                .then();

        Disposable heartbeat = Flux.interval(Protocol.PING_INTERVAL).subscribe(t -> {
            long idleMs = (System.nanoTime() - lastSeenNanos) / 1_000_000;
            if (idleMs > Protocol.IDLE_TIMEOUT.toMillis()) {
                log.warn("[{}] no frames for {} ms, closing", name, idleMs);
                close("idle timeout");
            } else {
                send(Frame.of(FrameType.PING));
            }
        });

        return Mono.firstWithSignal(send, receive, closed.asMono())
                .doFinally(sig -> {
                    heartbeat.dispose();
                    close(closeReason != null ? closeReason : "connection ended (" + sig + ")");
                });
    }
}
