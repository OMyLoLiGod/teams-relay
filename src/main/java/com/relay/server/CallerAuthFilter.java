package com.relay.server;

import com.relay.admin.AuditBuffer;
import com.relay.protocol.Protocol;
import com.relay.server.ServerProperties.Caller;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

/** /proxy/** 和 /api/**（/api/status 除外）都必须带 X-Relay-Token。 */
@Component
@Profile("server")
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
public class CallerAuthFilter implements WebFilter {

    public static final String CALLER_ATTR = "relay.caller";

    private final CallerRegistry callers;
    private final AuditBuffer auditBuffer;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        boolean protectedPath = path.startsWith("/proxy/") || (path.startsWith("/api/") && !path.equals("/api/status"));
        if (!protectedPath) {
            return chain.filter(exchange);
        }
        String token = exchange.getRequest().getHeaders().getFirst(Protocol.CALLER_TOKEN_HEADER);
        Caller caller = callers.authenticate(token).orElse(null);
        if (caller == null) {
            auditBuffer.add("UNAUTHORIZED", "-", null, exchange.getRequest().getMethod().name(), path, 401,
                    null, null, "unauthorized", token == null ? "missing token" : "invalid token");
            var response = exchange.getResponse();
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            byte[] body = ("{\"error\":\"unauthorized\",\"message\":\"missing or invalid "
                    + Protocol.CALLER_TOKEN_HEADER + "\"}").getBytes(StandardCharsets.UTF_8);
            return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
        }
        exchange.getAttributes().put(CALLER_ATTR, caller);
        return chain.filter(exchange);
    }
}
