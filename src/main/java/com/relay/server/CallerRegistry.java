package com.relay.server;

import com.relay.server.ServerProperties.Caller;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** 调用方令牌校验：只比较 SHA-256 摘要，常量时间比较。 */
@Slf4j
@Component
@Profile("server")
public class CallerRegistry {

    private final Map<Caller, byte[]> digests = new LinkedHashMap<>();

    public CallerRegistry(ServerProperties props) {
        for (Caller c : props.getCallers()) {
            if (c.getName() == null || c.getName().isBlank()) {
                throw new IllegalStateException("relay.server.callers[].name is required");
            }
            byte[] digest;
            if (c.getTokenSha256() != null && !c.getTokenSha256().isBlank()) {
                digest = HexFormat.of().parseHex(c.getTokenSha256().trim().toLowerCase());
            } else if (c.getToken() != null && !c.getToken().isBlank()) {
                digest = sha256(c.getToken());
            } else {
                throw new IllegalStateException("caller '" + c.getName() + "' needs token or token-sha256");
            }
            digests.put(c, digest);
        }
        log.info("loaded {} caller(s): {}", digests.size(), digests.keySet().stream().map(Caller::getName).toList());
    }

    public Optional<Caller> authenticate(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        byte[] presented = sha256(token);
        Caller match = null;
        for (Map.Entry<Caller, byte[]> e : digests.entrySet()) {
            // 不提前退出，避免时间侧信道
            if (MessageDigest.isEqual(presented, e.getValue())) {
                match = e.getKey();
            }
        }
        return Optional.ofNullable(match);
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
