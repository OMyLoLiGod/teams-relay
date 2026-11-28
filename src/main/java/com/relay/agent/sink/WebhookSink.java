package com.relay.agent.sink;

import com.relay.agent.AgentProperties;
import com.relay.protocol.RelayMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 直接调用 Teams Workflows 的 "Post to a channel when a webhook request is received" 触发器，
 * 消息格式为 Adaptive Card。如果公司开放了 webhook，用它比 OneDrive 延迟低得多。
 */
@Slf4j
public class WebhookSink implements MessageSink {

    private final AgentProperties.Webhook cfg;
    private final WebClient web = WebClient.create();

    public WebhookSink(AgentProperties.Webhook cfg) {
        if (cfg.getTargets().isEmpty() && (cfg.getDefaultUrl() == null || cfg.getDefaultUrl().isBlank())) {
            throw new IllegalStateException("relay.agent.sink.webhook needs targets or default-url");
        }
        this.cfg = cfg;
        log.info("webhook sink targets: {}", cfg.getTargets().keySet());
    }

    @Override
    public Mono<Void> deliver(RelayMessage m) {
        String url = cfg.getTargets().getOrDefault(m.target(), cfg.getDefaultUrl());
        if (url == null || url.isBlank()) {
            return Mono.error(new IllegalArgumentException("no webhook configured for target '" + m.target() + "'"));
        }
        return web.post().uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(card(m))
                .retrieve()
                .toBodilessEntity()
                .timeout(cfg.getTimeout())
                .doOnSuccess(r -> log.info("posted message id={} target={} status={}", m.id(), m.target(), r.getStatusCode()))
                .then();
    }

    static Map<String, Object> card(RelayMessage m) {
        List<Map<String, Object>> body = new ArrayList<>();
        if (m.title() != null && !m.title().isBlank()) {
            body.add(Map.of("type", "TextBlock", "text", m.title(), "weight", "Bolder", "size", "Medium",
                    "wrap", true, "color", color(m.level())));
        }
        body.add(Map.of("type", "TextBlock", "text", m.text(), "wrap", true));
        body.add(Map.of("type", "TextBlock", "text", m.caller() + " · " + m.createdAt(), "isSubtle", true,
                "size", "Small", "wrap", true));

        Map<String, Object> content = new LinkedHashMap<>();
        content.put("$schema", "http://adaptivecards.io/schemas/adaptive-card.json");
        content.put("type", "AdaptiveCard");
        content.put("version", "1.4");
        content.put("body", body);

        return Map.of("type", "message", "attachments", List.of(Map.of(
                "contentType", "application/vnd.microsoft.card.adaptive",
                "content", content)));
    }

    private static String color(String level) {
        if (level == null) {
            return "Default";
        }
        return switch (level.toLowerCase()) {
            case "error", "critical", "fatal" -> "Attention";
            case "warning", "warn" -> "Warning";
            case "success", "ok" -> "Good";
            default -> "Default";
        };
    }
}
