package com.relay.protocol;

import java.util.List;
import java.util.Map;

/**
 * agent 上报给 server 的白名单摘要（只读展示用）。不含注入头的值，只有头名。
 */
public record RouteSummary(
        String name,
        String baseUrl,
        List<String> allowMethods,
        List<String> allowPaths,
        List<String> denyPaths,
        Map<String, List<String>> methodPaths,
        List<String> stripHeaders,
        List<String> injectHeaderNames,
        boolean rewriteLocation,
        boolean rewriteBodyUrls,
        String responseTimeout,
        String maxRequestBody,
        int maxConcurrent) {
}
