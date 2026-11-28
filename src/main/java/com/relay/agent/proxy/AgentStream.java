package com.relay.agent.proxy;

import com.relay.protocol.Frame;
import com.relay.protocol.Protocol;
import com.relay.transport.FlowCredit;
import com.relay.transport.InboundBody;
import com.relay.transport.RelayConnection;
import lombok.Getter;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.concurrent.CancellationException;

/** agent 侧的一个转发流：接收请求体，调用上游，回传响应。 */
class AgentStream {

    @Getter
    private final String id;
    @Getter
    private final RelayConnection connection;
    @Getter
    private final InboundBody requestBody;
    @Getter
    private final FlowCredit responseCredit = new FlowCredit(Protocol.WINDOW_BYTES);
    private final Sinks.Empty<Void> cancelled = Sinks.empty();

    AgentStream(String id, RelayConnection connection) {
        this.id = id;
        this.connection = connection;
        this.requestBody = new InboundBody(n -> connection.send(Frame.window(id, n)));
    }

    Mono<Void> cancelled() {
        return cancelled.asMono();
    }

    private volatile boolean isCancelled;

    boolean isCancelled() {
        return isCancelled;
    }

    synchronized void cancel() {
        isCancelled = true;
        CancellationException e = new CancellationException("cancelled by server");
        cancelled.tryEmitEmpty();
        responseCredit.close(e);
        requestBody.fail(e);
    }
}
