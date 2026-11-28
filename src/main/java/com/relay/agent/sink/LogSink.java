package com.relay.agent.sink;

import com.relay.protocol.RelayMessage;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/** 只打日志，用于联调。 */
@Slf4j
public class LogSink implements MessageSink {

    @Override
    public Mono<Void> deliver(RelayMessage m) {
        return Mono.fromRunnable(() -> log.info("[log-sink] message id={} target={} level={} title={} text={}",
                m.id(), m.target(), m.level(), m.title(), m.text()));
    }
}
