package com.relay.admin;

import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;

import java.util.List;
import java.util.Locale;

/**
 * 管理页面上显示的一段文字（英文 + 中文）。在 HTTP 边界按请求的 Accept-Language 选一种语言输出：
 * zh 开头用中文，其他一律英文。
 */
public record Text(String en, String zh) {

    public static Text of(String en, String zh) {
        return new Text(en, zh);
    }

    /** 两种语言相同（例如纯技术信息）。 */
    public static Text raw(String s) {
        return new Text(s, s);
    }

    public String in(String lang) {
        return "zh".equals(lang) && zh != null ? zh : en;
    }

    public Text prefixed(String prefix) {
        return new Text(prefix + en, prefix + zh);
    }

    public static List<String> in(List<Text> texts, String lang) {
        return texts.stream().map(t -> t.in(lang)).toList();
    }

    /** "zh" 或 "en"。 */
    public static String lang(ServerHttpRequest req) {
        String al = req.getHeaders().getFirst(HttpHeaders.ACCEPT_LANGUAGE);
        return al != null && al.trim().toLowerCase(Locale.ROOT).startsWith("zh") ? "zh" : "en";
    }

    @Override
    public String toString() {
        return en;
    }
}
