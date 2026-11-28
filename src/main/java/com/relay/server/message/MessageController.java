package com.relay.server.message;

import com.relay.protocol.FrameHeader;
import com.relay.server.CallerAuthFilter;
import com.relay.server.ServerProperties.Caller;
import com.relay.server.agent.AgentHub;
import com.relay.server.agent.AgentSession;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@Profile("server")
@RequiredArgsConstructor
public class MessageController {

    private final MessageService messages;
    private final MessageStore store;
    private final AgentHub hub;

    /**
     * POST /api/messages
     * {"target":"ops","title":"构建失败","text":"job xxx failed","level":"error","idempotencyKey":"build-123"}
     * -> 202 {"id": "...", "status": "QUEUED", "duplicate": false}；重复的 idempotencyKey -> 200, duplicate=true
     */
    @PostMapping("/api/messages")
    public ResponseEntity<Map<String, Object>> send(@RequestBody MessageService.SendRequest req, ServerWebExchange exchange) {
        Caller caller = exchange.getAttribute(CallerAuthFilter.CALLER_ATTR);
        MessageStore.InsertResult r = messages.enqueue(caller, req);
        return ResponseEntity.status(r.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED)
                .body(Map.of("id", r.message().id(), "status", r.message().status().name(), "duplicate", r.duplicate()));
    }

    /** 查询消息状态（只能查自己发的；完结的消息保留 relay.server.messages.retention）。 */
    @GetMapping("/api/messages/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String id, ServerWebExchange exchange) {
        Caller caller = exchange.getAttribute(CallerAuthFilter.CALLER_ATTR);
        return messages.find(caller, id)
                .map(m -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("id", m.id());
                    body.put("target", m.target());
                    body.put("status", m.status().name());
                    body.put("attempts", m.attempts());
                    body.put("createdAt", Instant.ofEpochMilli(m.createdAt()).toString());
                    body.put("deliveredAt", m.deliveredAt() == null ? null : Instant.ofEpochMilli(m.deliveredAt()).toString());
                    body.put("lastError", m.lastError());
                    return ResponseEntity.ok(body);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    /** 不需要令牌：只暴露连接状态和计数，不含敏感信息（且只监听 127.0.0.1）。 */
    @GetMapping("/api/status")
    public Map<String, Object> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        AgentSession s = hub.active().orElse(null);
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("connected", s != null);
        if (s != null) {
            agent.put("commonName", s.getCommonName());
            agent.put("remoteAddress", s.getRemoteAddress());
            agent.put("version", s.getAgentVersion());
            agent.put("connectedAt", s.getConnectedAt().toString());
            agent.put("activeProxyStreams", s.activeStreams());
        }
        body.put("agent", agent);
        body.put("messages", store.countsByStatus());
        FrameHeader st = hub.getLastAgentStatus();
        if (st != null) {
            Map<String, Object> outbox = new LinkedHashMap<>();
            outbox.put("stuckFiles", st.getStuckFiles());
            outbox.put("oldestStuckSeconds", st.getOldestStuckSeconds());
            outbox.put("reportedAt", String.valueOf(hub.getLastAgentStatusAt()));
            body.put("outbox", outbox);
        }
        return body;
    }
}
