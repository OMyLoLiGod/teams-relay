package com.relay.admin;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.WebFilter;

import java.net.URI;

/**
 * 管理页面（React 打包后的静态文件在 classpath:/static/admin/）。server 和 agent 两种模式共用同一套页面，
 * 页面通过 /admin/api/me 判断自己运行在哪一端。
 */
@Configuration
public class AdminWebConfig {

    static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data:; font-src 'self' data:; connect-src 'self'; object-src 'none'; "
            + "base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

    @Bean
    RouterFunction<ServerResponse> adminPages() {
        ClassPathResource index = new ClassPathResource("static/admin/index.html");
        return RouterFunctions.route()
                // 相对地址：放在 nginx 的路径前缀后面也能跳对
                .GET("/admin", req -> ServerResponse.status(302).location(URI.create("admin/")).build())
                .GET("/admin/", req -> index.exists()
                        ? ServerResponse.ok().contentType(MediaType.TEXT_HTML)
                        .cacheControl(CacheControl.noCache()).bodyValue(index)
                        : ServerResponse.status(404).contentType(MediaType.TEXT_PLAIN)
                        .bodyValue("admin UI is not included in this build (built with -Dfrontend.skip)"))
                .build();
    }

    /** /admin/** 的安全响应头；接口响应不缓存。 */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    WebFilter adminSecurityHeaders() {
        return (exchange, chain) -> {
            String path = exchange.getRequest().getPath().value();
            if (path.equals("/admin") || path.startsWith("/admin/")) {
                HttpHeaders h = exchange.getResponse().getHeaders();
                h.set("Content-Security-Policy", CSP);
                h.set("X-Content-Type-Options", "nosniff");
                h.set("X-Frame-Options", "DENY");
                h.set("Referrer-Policy", "no-referrer");
                if (path.startsWith("/admin/api/")) {
                    h.setCacheControl(CacheControl.noStore());
                }
            }
            return chain.filter(exchange);
        };
    }
}
