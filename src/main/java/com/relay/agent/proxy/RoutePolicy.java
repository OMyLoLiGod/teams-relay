package com.relay.agent.proxy;

import com.relay.agent.AgentProperties.Route;
import lombok.Getter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.UriUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 一条白名单路由的编译结果。判断顺序：方法 -> 路径规范化 -> denyPaths -> allowPaths -> methodPaths。
 * 路径先做一次百分号解码再匹配，并拒绝 ..、//、\、;、二次编码等常见绕过手法。
 */
public class RoutePolicy {

    private static final PathPatternParser PARSER = new PathPatternParser();

    static {
        PARSER.setCaseSensitive(false);
    }

    @Getter
    private final String name;
    @Getter
    private final String baseUrl;
    private final Set<String> methods;
    private final List<PathPattern> allow;
    private final List<PathPattern> deny;
    private final Map<String, List<PathPattern>> methodPaths;
    private final Set<String> strip;
    private final Map<String, String> inject;
    @Getter
    private final boolean rewriteLocation;
    @Getter
    private final boolean rewriteBodyUrls;
    @Getter
    private final Duration responseTimeout;
    @Getter
    private final long maxRequestBody;
    private final int maxConcurrent;
    private final AtomicInteger inflight = new AtomicInteger();

    public RoutePolicy(String name, Route cfg) {
        if (cfg.getBaseUrl() == null || cfg.getBaseUrl().isBlank()) {
            throw new IllegalStateException("relay.agent.routes." + name + ".base-url is required");
        }
        URI base = URI.create(cfg.getBaseUrl());
        if (!"https".equalsIgnoreCase(base.getScheme()) && !"http".equalsIgnoreCase(base.getScheme())) {
            throw new IllegalStateException("relay.agent.routes." + name + ".base-url must be http(s)");
        }
        this.name = name;
        this.baseUrl = cfg.getBaseUrl().endsWith("/")
                ? cfg.getBaseUrl().substring(0, cfg.getBaseUrl().length() - 1) : cfg.getBaseUrl();
        this.methods = cfg.getAllowMethods().stream().map(m -> m.toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
        this.allow = cfg.getAllowPaths().stream().map(PARSER::parse).toList();
        this.deny = cfg.getDenyPaths().stream().map(PARSER::parse).toList();
        Map<String, List<PathPattern>> mp = new java.util.HashMap<>();
        cfg.getMethodPaths().forEach((m, patterns) -> {
            String method = m.toUpperCase(Locale.ROOT);
            if (!methods.contains(method)) {
                throw new IllegalStateException("relay.agent.routes." + name + ".method-paths." + m
                        + ": method must also be listed in allow-methods");
            }
            mp.put(method, patterns.stream().map(PARSER::parse).toList());
        });
        this.methodPaths = Map.copyOf(mp);
        this.strip = cfg.getStripHeaders().stream().map(h -> h.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        this.inject = Map.copyOf(cfg.getInjectHeaders());
        this.rewriteLocation = cfg.isRewriteLocation();
        this.rewriteBodyUrls = cfg.isRewriteBodyUrls();
        this.responseTimeout = cfg.getResponseTimeout();
        this.maxRequestBody = cfg.getMaxRequestBody().toBytes();
        this.maxConcurrent = cfg.getMaxConcurrent();
    }

    /**
     * 规则判断的详细结果（管理页面的规则测试器用）。
     *
     * @param stage  在哪一步做出的决定：method / path / deny / allow / method-paths / ok
     * @param rule   命中的规则（放行时是匹配到的 allow-paths / method-paths 规则，可能为空）
     * @param reason 拒绝原因（放行时为空）
     */
    public record Decision(boolean allowed, String stage, String rule, String reason, String normalizedPath) {
        static Decision deny(String stage, String rule, String reason, String path) {
            return new Decision(false, stage, rule, reason, path);
        }
    }

    /** @return 拒绝原因；空表示允许。 */
    public Optional<String> check(String method, String rawPath) {
        Decision d = explain(method, rawPath);
        return d.allowed() ? Optional.empty() : Optional.of(d.reason());
    }

    public Decision explain(String method, String rawPath) {
        if (method == null || !methods.contains(method.toUpperCase(Locale.ROOT))) {
            return Decision.deny("method", null, "method " + method + " not allowed on route '" + name + "'", null);
        }
        if (rawPath == null || !rawPath.startsWith("/")) {
            return Decision.deny("path", null, "invalid path", null);
        }
        String decoded;
        try {
            decoded = UriUtils.decode(rawPath, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return Decision.deny("path", null, "invalid percent-encoding in path", null);
        }
        if (decoded.contains("%") || decoded.contains("..") || decoded.contains("//")
                || decoded.contains("\\") || decoded.contains(";") || hasControlChars(decoded)) {
            return Decision.deny("path", null, "suspicious path rejected", decoded);
        }
        PathContainer path = PathContainer.parsePath(decoded);
        for (PathPattern p : deny) {
            if (p.matches(path)) {
                return Decision.deny("deny", p.getPatternString(), "path denied by rule " + p.getPatternString(), decoded);
            }
        }
        String allowedBy = null;
        if (!allow.isEmpty()) {
            allowedBy = allow.stream().filter(p -> p.matches(path)).map(PathPattern::getPatternString).findFirst().orElse(null);
            if (allowedBy == null) {
                return Decision.deny("allow", null, "path not in allow list of route '" + name + "'", decoded);
            }
        }
        List<PathPattern> onlyOn = methodPaths.get(method.toUpperCase(Locale.ROOT));
        if (onlyOn != null) {
            String mp = onlyOn.stream().filter(p -> p.matches(path)).map(PathPattern::getPatternString).findFirst().orElse(null);
            if (mp == null) {
                return Decision.deny("method-paths", null, "method " + method.toUpperCase(Locale.ROOT) + " on route '" + name
                        + "' is only allowed for " + onlyOn.stream().map(PathPattern::getPatternString).toList(), decoded);
            }
            allowedBy = mp;
        }
        return new Decision(true, "ok", allowedBy, null, decoded);
    }

    /** 当前正在进行的请求数。 */
    public int inflight() {
        return inflight.get();
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }

    public URI target(String rawPath, String rawQuery) {
        return URI.create(baseUrl + rawPath + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery));
    }

    public HttpHeaders outboundHeaders(Map<String, List<String>> in) {
        HttpHeaders out = new HttpHeaders();
        if (in != null) {
            in.forEach((k, v) -> {
                String lower = k.toLowerCase(Locale.ROOT);
                if (strip.contains(lower)) {
                    return;
                }
                // 需要改写 body 时要求上游返回未压缩内容
                if (rewriteBodyUrls && lower.equals("accept-encoding")) {
                    return;
                }
                out.addAll(k, v);
            });
        }
        inject.forEach(out::set);
        return out;
    }

    public boolean tryAcquire() {
        while (true) {
            int n = inflight.get();
            if (n >= maxConcurrent) {
                return false;
            }
            if (inflight.compareAndSet(n, n + 1)) {
                return true;
            }
        }
    }

    public void release() {
        inflight.decrementAndGet();
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < 0x20 || s.charAt(i) == 0x7f) {
                return true;
            }
        }
        return false;
    }
}
