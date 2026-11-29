package com.relay.agent.proxy;

import com.relay.agent.AgentProperties.Route;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一条路由的"原始"配置：和 agent.yml / routes.yml 里写的一样，${ENV} 占位符不展开，
 * 时间和大小保持 "60s"、"1MB" 这样的写法。控制台读写的就是这个结构。
 */
public record RouteForm(
        String baseUrl,
        List<String> allowMethods,
        List<String> allowPaths,
        List<String> denyPaths,
        Map<String, List<String>> methodPaths,
        List<String> stripHeaders,
        Map<String, String> injectHeaders,
        Boolean rewriteLocation,
        Boolean rewriteBodyUrls,
        String responseTimeout,
        String maxRequestBody,
        Integer maxConcurrent,
        String description) {

    /** 补上默认值（和 {@link Route} 的默认值一致），并去掉空白项。 */
    public RouteForm normalized() {
        Route d = new Route();
        return new RouteForm(
                baseUrl == null ? null : baseUrl.trim(),
                clean(allowMethods == null ? d.getAllowMethods() : allowMethods, true),
                clean(allowPaths, false),
                clean(denyPaths, false),
                cleanMap(methodPaths),
                clean(stripHeaders, false),
                injectHeaders == null ? new LinkedHashMap<>() : new LinkedHashMap<>(injectHeaders),
                rewriteLocation == null ? d.isRewriteLocation() : rewriteLocation,
                rewriteBodyUrls == null ? d.isRewriteBodyUrls() : rewriteBodyUrls,
                blank(responseTimeout) ? com.relay.admin.Durations.format(d.getResponseTimeout()) : responseTimeout.trim(),
                blank(maxRequestBody) ? size(d.getMaxRequestBody()) : maxRequestBody.trim(),
                maxConcurrent == null ? d.getMaxConcurrent() : maxConcurrent,
                blank(description) ? null : description.trim());
    }

    /** 从已绑定的 {@link Route}（未展开占位符的那份）转换。 */
    public static RouteForm from(Route r) {
        return new RouteForm(r.getBaseUrl(), r.getAllowMethods(), r.getAllowPaths(), r.getDenyPaths(), r.getMethodPaths(),
                r.getStripHeaders(), r.getInjectHeaders(), r.isRewriteLocation(), r.isRewriteBodyUrls(),
                com.relay.admin.Durations.format(r.getResponseTimeout()), size(r.getMaxRequestBody()), r.getMaxConcurrent(),
                null).normalized();
    }

    /**
     * 转成运行时的 {@link Route}。
     *
     * @param resolver 展开 ${ENV} 占位符
     */
    public Route toRoute(java.util.function.UnaryOperator<String> resolver) {
        Route r = new Route();
        r.setBaseUrl(resolver.apply(baseUrl));
        r.setAllowMethods(new ArrayList<>(allowMethods));
        r.setAllowPaths(new ArrayList<>(allowPaths));
        r.setDenyPaths(new ArrayList<>(denyPaths));
        r.setMethodPaths(new LinkedHashMap<>(methodPaths));
        r.setStripHeaders(new ArrayList<>(stripHeaders));
        Map<String, String> inject = new LinkedHashMap<>();
        injectHeaders.forEach((k, v) -> inject.put(k, resolver.apply(v)));
        r.setInjectHeaders(inject);
        r.setRewriteLocation(Boolean.TRUE.equals(rewriteLocation));
        r.setRewriteBodyUrls(Boolean.TRUE.equals(rewriteBodyUrls));
        r.setResponseTimeout(parseDuration(responseTimeout));
        r.setMaxRequestBody(DataSize.parse(maxRequestBody));
        r.setMaxConcurrent(maxConcurrent);
        return r;
    }

    static Duration parseDuration(String s) {
        return DurationStyle.detectAndParse(s);
    }

    static String size(DataSize s) {
        long b = s.toBytes();
        if (b > 0 && b % (1024L * 1024 * 1024) == 0) {
            return b / (1024L * 1024 * 1024) + "GB";
        }
        if (b > 0 && b % (1024L * 1024) == 0) {
            return b / (1024L * 1024) + "MB";
        }
        if (b > 0 && b % 1024 == 0) {
            return b / 1024 + "KB";
        }
        return b + "B";
    }

    private static List<String> clean(List<String> in, boolean upper) {
        List<String> out = new ArrayList<>();
        if (in != null) {
            for (String s : in) {
                if (s != null && !s.isBlank()) {
                    String v = upper ? s.trim().toUpperCase(java.util.Locale.ROOT) : s.trim();
                    if (!out.contains(v)) {
                        out.add(v);
                    }
                }
            }
        }
        return out;
    }

    private static Map<String, List<String>> cleanMap(Map<String, List<String>> in) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (in != null) {
            in.forEach((k, v) -> {
                if (k != null && !k.isBlank()) {
                    out.put(k.trim().toUpperCase(java.util.Locale.ROOT), clean(v, false));
                }
            });
        }
        return out;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
