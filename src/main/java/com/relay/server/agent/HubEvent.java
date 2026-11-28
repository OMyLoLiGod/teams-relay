package com.relay.server.agent;

public sealed interface HubEvent {

    record Connected(AgentSession session) implements HubEvent {
    }

    record Disconnected(AgentSession session) implements HubEvent {
    }

    record MessageAck(String id, boolean ok, String error) implements HubEvent {
    }
}
