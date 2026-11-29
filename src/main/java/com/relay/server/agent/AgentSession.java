package com.relay.server.agent;

import com.relay.protocol.Frame;
import com.relay.server.agent.RelayExceptions.AgentUnavailableException;
import com.relay.transport.RelayConnection;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 一个已认证的 agent 连接。 */
@Slf4j
public class AgentSession {

    private final AgentHub hub;
    private final RelayConnection connection;
    @Getter
    private final String commonName;
    @Getter
    private final String remoteAddress;
    @Getter
    private final Instant connectedAt = Instant.now();
    @Getter
    private volatile String agentVersion;
    /** agent 出示的客户端证书链（[0] 是 agent 证书）。 */
    @Getter
    private final List<X509Certificate> peerChain;
    private final Map<String, ServerStream> streams = new ConcurrentHashMap<>();

    AgentSession(AgentHub hub, RelayConnection connection, String commonName, String remoteAddress,
                 List<X509Certificate> peerChain) {
        this.peerChain = peerChain == null ? List.of() : List.copyOf(peerChain);
        this.hub = hub;
        this.connection = connection;
        this.commonName = commonName;
        this.remoteAddress = remoteAddress;
    }

    public RelayConnection connection() {
        return connection;
    }

    public ServerStream openStream(String id) {
        ServerStream s = new ServerStream(id, this);
        streams.put(id, s);
        return s;
    }

    public int activeStreams() {
        return streams.size();
    }

    void remove(String id) {
        streams.remove(id);
    }

    void setAgentVersion(String v) {
        this.agentVersion = v;
    }

    void onFrame(Frame f) {
        switch (f.type()) {
            case HELLO -> hub.onHello(this, f);
            case RESP_START -> withStream(f, s -> s.onStart(f.header()));
            case RESP_BODY -> withStream(f, s -> s.getResponseBody().push(f.payload()));
            case RESP_END -> withStream(f, ServerStream::onEnd);
            case ERROR -> withStream(f, s -> s.onError(
                    f.header().getStatus() == null ? 502 : f.header().getStatus(), f.header().getMessage()));
            case CANCEL -> withStream(f, s -> s.onError(502, "agent cancelled the request"));
            case WINDOW -> withStream(f, s -> s.getRequestCredit().grant(f.header().getN()));
            case MSG_ACK -> hub.onMessageAck(f.header());
            case AGENT_STATUS -> hub.onAgentStatus(f.header());
            default -> log.warn("unexpected frame from agent: {}", f.type());
        }
    }

    private void withStream(Frame f, java.util.function.Consumer<ServerStream> action) {
        ServerStream s = streams.get(f.id());
        if (s != null) {
            action.accept(s);
        }
    }

    void closeAllStreams(String reason) {
        List<ServerStream> all = List.copyOf(streams.values());
        all.forEach(s -> s.fail(new AgentUnavailableException(reason)));
        streams.clear();
    }

    @Override
    public String toString() {
        return commonName + "@" + remoteAddress;
    }
}
