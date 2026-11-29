package com.relay.server;

import com.relay.server.ServerProperties.Caller;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 调用方令牌校验：只比较 SHA-256 摘要，常量时间比较。
 * 调用方列表可以在运行时整体替换（管理页面修改后热加载），替换是原子的。
 */
@Slf4j
@Component
@Profile("server")
public class CallerRegistry {

    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    public static final Pattern ROUTE = Pattern.compile("\\*|[A-Za-z0-9_-]{1,64}");
    private static final Pattern HEX64 = Pattern.compile("[0-9a-fA-F]{64}");

    /** 一个已编译的调用方：配置 + 令牌摘要。 */
    public record Entry(Caller caller, byte[] digest) {
        public String digestHex() {
            return HexFormat.of().formatHex(digest);
        }
    }

    private volatile List<Entry> entries;

    public CallerRegistry(ServerProperties props) {
        this.entries = compile(props.getCallers());
        log.info("loaded {} caller(s) from server.yml: {}", entries.size(), names());
    }

    /** 校验并编译；有错误时抛 IllegalArgumentException，原列表不受影响。 */
    public static List<Entry> compile(List<Caller> callers) {
        List<Entry> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Caller c : callers) {
            String name = c.getName();
            if (name == null || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("caller name '" + name + "' is invalid (letters, digits, _ . -, max 64)");
            }
            if (!seen.add(name)) {
                throw new IllegalArgumentException("duplicate caller name '" + name + "'");
            }
            for (String r : c.getRoutes()) {
                if (r == null || !ROUTE.matcher(r).matches()) {
                    throw new IllegalArgumentException("caller '" + name + "': invalid route name '" + r + "'");
                }
            }
            byte[] digest;
            if (c.getTokenSha256() != null && !c.getTokenSha256().isBlank()) {
                String hex = c.getTokenSha256().trim();
                if (!HEX64.matcher(hex).matches()) {
                    throw new IllegalArgumentException("caller '" + name + "': token-sha256 must be 64 hex characters");
                }
                digest = HexFormat.of().parseHex(hex.toLowerCase());
            } else if (c.getToken() != null && !c.getToken().isBlank()) {
                digest = sha256(c.getToken());
            } else {
                throw new IllegalArgumentException("caller '" + name + "' needs token or token-sha256");
            }
            out.add(new Entry(c, digest));
        }
        return List.copyOf(out);
    }

    /** 原子替换全部调用方（已经在请求处理中的调用不受影响）。 */
    public void replace(List<Entry> compiled, String source) {
        this.entries = compiled;
        log.info("caller list replaced from {}: {}", source, names());
    }

    public List<Entry> entries() {
        return entries;
    }

    public Optional<Caller> authenticate(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        byte[] presented = sha256(token);
        Caller match = null;
        for (Entry e : entries) {
            // 不提前退出，避免时间侧信道
            if (MessageDigest.isEqual(presented, e.digest())) {
                match = e.caller();
            }
        }
        return Optional.ofNullable(match);
    }

    private List<String> names() {
        return entries.stream().map(e -> e.caller().getName()).toList();
    }

    public static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
