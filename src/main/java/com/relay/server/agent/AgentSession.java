package com.relay.server.agent;

import com.relay.protocol.Frame;
import com.relay.transport.RelayConnection;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;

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

    AgentSession(AgentHub hub, RelayConnection connection, String commonName, String remoteAddress) {
        this.hub = hub;
        this.connection = connection;
        this.commonName = commonName;
        this.remoteAddress = remoteAddress;
    }

    public RelayConnection connection() {
        return connection;
    }

    void setAgentVersion(String v) {
        this.agentVersion = v;
    }

    void onFrame(Frame f) {
        switch (f.type()) {
            case HELLO -> hub.onHello(this, f);
            case MSG_ACK -> hub.onMessageAck(f.header());
            case AGENT_STATUS -> hub.onAgentStatus(f.header());
            default -> log.warn("unexpected frame from agent: {}", f.type());
        }
    }

    @Override
    public String toString() {
        return commonName + "@" + remoteAddress;
    }
}
