package com.relay.server.agent;

import com.relay.protocol.Frame;
import com.relay.protocol.FrameHeader;
import com.relay.protocol.FrameType;
import com.relay.protocol.Protocol;
import com.relay.server.agent.RelayExceptions.AgentErrorException;
import com.relay.transport.FlowCredit;
import com.relay.transport.InboundBody;
import lombok.Getter;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.concurrent.CancellationException;

/** server 侧的一个转发流：请求体发往 agent，等待并接收 agent 回传的响应。 */
public class ServerStream {

    @Getter
    private final String id;
    private final AgentSession session;
    @Getter
    private final FlowCredit requestCredit = new FlowCredit(Protocol.WINDOW_BYTES);
    @Getter
    private final InboundBody responseBody;
    private final Sinks.One<FrameHeader> start = Sinks.one();
    private final Sinks.Empty<Void> done = Sinks.empty();
    private boolean finished;

    ServerStream(String id, AgentSession session) {
        this.id = id;
        this.session = session;
        this.responseBody = new InboundBody(n -> session.connection().send(Frame.window(id, n)));
    }

    /** RESP_START 到达时完成。 */
    public Mono<FrameHeader> responseStart() {
        return start.asMono();
    }

    /** 流结束（任何原因）时完成，用于终止请求体上传。 */
    public Mono<Void> done() {
        return done.asMono();
    }

    synchronized void onStart(FrameHeader h) {
        start.tryEmitValue(h);
    }

    synchronized void onEnd() {
        responseBody.complete();
        finish();
    }

    synchronized void onError(int status, String message) {
        fail(new AgentErrorException(status, message));
    }

    synchronized void fail(Throwable t) {
        start.tryEmitError(t);
        responseBody.fail(t);
        finish();
    }

    /** 调用方放弃（断开/超时）：通知 agent 停止上游调用。 */
    public synchronized void cancel() {
        if (finished) {
            return;
        }
        session.connection().send(Frame.of(FrameType.CANCEL, id));
        start.tryEmitError(new CancellationException("cancelled"));
        responseBody.fail(new CancellationException("cancelled"));
        finish();
    }

    public synchronized boolean isFinished() {
        return finished;
    }

    private void finish() {
        if (finished) {
            return;
        }
        finished = true;
        done.tryEmitEmpty();
        requestCredit.close(new CancellationException("stream finished"));
        session.remove(id);
    }
}
