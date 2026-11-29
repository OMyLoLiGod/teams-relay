package com.relay.server.admin;

import com.relay.admin.AdminPrincipal;
import com.relay.admin.Text;
import com.relay.server.CallerRegistry;
import com.relay.server.ServerProperties;
import com.relay.server.ServerProperties.AdminUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * /admin/api/** 的认证：请求头 Authorization: Bearer &lt;管理员令牌&gt;。
 * <ul>
 *   <li>没有配置 relay.server.admin.users 时，管理接口一律 404（管理页面默认关闭）；</li>
 *   <li>viewer 只能 GET；admin 才能修改；</li>
 *   <li>调用方令牌（X-Relay-Token）不能用来访问管理接口，管理员令牌也不能用来转发或发消息。</li>
 * </ul>
 */
@Slf4j
@Component
@Profile("server")
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class AdminAuthFilter implements WebFilter {

    private static final Set<String> ROLES = Set.of(AdminPrincipal.ADMIN, AdminPrincipal.VIEWER);

    private record User(AdminPrincipal principal, byte[] digest) {
    }

    private final List<User> users = new ArrayList<>();

    public AdminAuthFilter(ServerProperties props) {
        for (AdminUser u : props.getAdmin().getUsers()) {
            if (u.getName() == null || !CallerRegistry.NAME.matcher(u.getName()).matches()) {
                throw new IllegalStateException("relay.server.admin.users[].name '" + u.getName() + "' is invalid");
            }
            String role = u.getRole() == null ? AdminPrincipal.ADMIN : u.getRole().trim().toLowerCase();
            if (!ROLES.contains(role)) {
                throw new IllegalStateException("relay.server.admin.users '" + u.getName() + "': role must be admin or viewer");
            }
            byte[] digest;
            if (u.getTokenSha256() != null && !u.getTokenSha256().isBlank()) {
                digest = HexFormat.of().parseHex(u.getTokenSha256().trim().toLowerCase());
            } else if (u.getToken() != null && !u.getToken().isBlank()) {
                digest = CallerRegistry.sha256(u.getToken());
            } else {
                throw new IllegalStateException("relay.server.admin.users '" + u.getName() + "' needs token or token-sha256");
            }
            users.add(new User(new AdminPrincipal(u.getName(), role), digest));
        }
        if (users.isEmpty()) {
            log.info("admin UI disabled (no relay.server.admin.users configured)");
        } else {
            log.info("admin UI enabled at /admin/ for: {}", users.stream()
                    .map(x -> x.principal().name() + "(" + x.principal().role() + ")").toList());
        }
    }

    public boolean enabled() {
        return !users.isEmpty();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith("/admin/api/")) {
            return chain.filter(exchange);
        }
        if (path.equals("/admin/api/info") && exchange.getRequest().getMethod() == HttpMethod.GET) {
            return chain.filter(exchange);   // login page: which console is this (no secrets)
        }
        if (users.isEmpty()) {
            return reject(exchange, HttpStatus.NOT_FOUND, "admin_disabled",
                    Text.of("The admin UI is disabled: configure relay.server.admin.users in server.yml",
                            "管理页面未启用：在 server.yml 里配置 relay.server.admin.users"));
        }
        String auth = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        AdminPrincipal who = null;
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            byte[] presented = CallerRegistry.sha256(auth.substring(7).trim());
            for (User u : users) {
                if (MessageDigest.isEqual(presented, u.digest())) {
                    who = u.principal();
                }
            }
        }
        if (who == null) {
            log.warn("admin API: rejected {} {} from {} (missing or invalid admin token)",
                    exchange.getRequest().getMethod(), path, exchange.getRequest().getRemoteAddress());
            return reject(exchange, HttpStatus.UNAUTHORIZED, "unauthorized",
                    Text.of("Missing or invalid admin token", "管理员令牌缺失或不正确"));
        }
        HttpMethod m = exchange.getRequest().getMethod();
        if (!(m == HttpMethod.GET || m == HttpMethod.HEAD) && !who.canWrite()) {
            return reject(exchange, HttpStatus.FORBIDDEN, "read_only",
                    Text.of("This account (viewer) is read-only", "当前账号（viewer）只能查看，不能修改"));
        }
        exchange.getAttributes().put(AdminPrincipal.ATTR, who);
        return chain.filter(exchange);
    }

    static Mono<Void> reject(ServerWebExchange exchange, HttpStatus status, String code, Text text) {
        String message = text.in(Text.lang(exchange.getRequest()));
        var response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String json = "{\"error\":\"" + code + "\",\"message\":\"" + message.replace("\"", "'") + "\",\"details\":[]}";
        return response.writeWith(Mono.just(response.bufferFactory().wrap(json.getBytes(StandardCharsets.UTF_8))));
    }
}
