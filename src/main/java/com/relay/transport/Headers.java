package com.relay.transport;

import com.relay.protocol.Protocol;
import org.springframework.http.HttpHeaders;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 代理时需要丢弃的逐跳头（hop-by-hop）及内部头。 */
public final class Headers {

    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "proxy-connection",
            "te", "trailer", "trailers", "transfer-encoding", "upgrade", "host", "expect",
            "forwarded", "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "x-forwarded-port",
            Protocol.CALLER_TOKEN_HEADER.toLowerCase(Locale.ROOT));

    private Headers() {
    }

    /** 转成可序列化的 Map，同时去掉逐跳头以及 Connection 头里点名的头。 */
    public static Map<String, List<String>> toForwardable(HttpHeaders in) {
        Set<String> extra = connectionTokens(in.get(HttpHeaders.CONNECTION));
        Map<String, List<String>> out = new LinkedHashMap<>();
        in.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!HOP_BY_HOP.contains(lower) && !extra.contains(lower)) {
                out.put(name, new ArrayList<>(values));
            }
        });
        return out;
    }

    public static HttpHeaders toHttpHeaders(Map<String, List<String>> in) {
        HttpHeaders out = new HttpHeaders();
        if (in != null) {
            in.forEach((name, values) -> {
                if (!HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT))) {
                    out.addAll(name, values);
                }
            });
        }
        return out;
    }

    private static Set<String> connectionTokens(List<String> values) {
        if (values == null) {
            return Set.of();
        }
        Set<String> tokens = new java.util.HashSet<>();
        for (String v : values) {
            for (String t : v.split(",")) {
                tokens.add(t.trim().toLowerCase(Locale.ROOT));
            }
        }
        return tokens;
    }
}
