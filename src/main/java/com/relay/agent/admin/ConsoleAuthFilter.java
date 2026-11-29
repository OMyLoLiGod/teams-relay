package com.relay.agent.admin;

import com.relay.admin.AdminPrincipal;
import com.relay.admin.Text;
import com.relay.agent.AgentProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

/**
 * Mac 本机控制台的保护：
 * <ul>
 *   <li>只允许监听回环地址（启动时检查 server.address，不是回环就拒绝启动）；</li>
 *   <li>Host 头必须是 127.0.0.1 / localhost / [::1]（防 DNS rebinding：恶意网页把自己的域名解析到 127.0.0.1）；</li>
 *   <li>/admin/api/** 必须带控制台令牌（Authorization: Bearer），令牌存在 ~/.relay/console-token（600）。
 *       自定义请求头会触发 CORS 预检，而控制台不允许跨域，所以别的网页无法替用户发请求（防 CSRF）；</li>
 *   <li>修改类请求如果带了 Origin，必须是本机控制台自己的地址。</li>
 * </ul>
 */
@Slf4j
@Component
@Profile("agent")
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class ConsoleAuthFilter implements WebFilter {

    private static final Set<String> LOCAL_HOSTS = Set.of("127.0.0.1", "localhost", "[::1]");

    private final byte[] tokenDigest;
    private final Path tokenFile;

    public ConsoleAuthFilter(AgentProperties props, @Value("${server.address:127.0.0.1}") String address) {
        try {
            if (!InetAddress.getByName(address).isLoopbackAddress()) {
                throw new IllegalStateException("the agent console must listen on a loopback address, but server.address="
                        + address + ". Set server.address: 127.0.0.1 (or disable the console with "
                        + "spring.main.web-application-type: none)");
            }
        } catch (UnknownHostException e) {
            throw new IllegalStateException("invalid server.address " + address, e);
        }
        this.tokenFile = Path.of(props.getConsole().getTokenFile()).toAbsolutePath();
        this.tokenDigest = digest(loadOrCreateToken(tokenFile));
    }

    public Path tokenFile() {
        return tokenFile;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String host = hostOnly(exchange.getRequest().getHeaders().getFirst(HttpHeaders.HOST));
        if (host == null || !LOCAL_HOSTS.contains(host)) {
            log.warn("console: rejected request with Host '{}' (only 127.0.0.1 / localhost allowed)",
                    exchange.getRequest().getHeaders().getFirst(HttpHeaders.HOST));
            return reject(exchange, HttpStatus.FORBIDDEN, "forbidden_host",
                    Text.of("Open the console via http://127.0.0.1", "只能用 http://127.0.0.1 访问控制台"));
        }
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith("/admin/api/")) {
            return chain.filter(exchange);
        }
        if (path.equals("/admin/api/info") && exchange.getRequest().getMethod() == HttpMethod.GET) {
            return chain.filter(exchange);   // login page: which console is this (no secrets)
        }
        HttpMethod m = exchange.getRequest().getMethod();
        String origin = exchange.getRequest().getHeaders().getOrigin();
        if (origin != null && !(m == HttpMethod.GET || m == HttpMethod.HEAD) && !sameOrigin(origin, exchange)) {
            return reject(exchange, HttpStatus.FORBIDDEN, "forbidden_origin",
                    Text.of("Changes from other web pages are not allowed", "不允许从其他网页修改控制台配置"));
        }
        String auth = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (auth == null || !auth.regionMatches(true, 0, "Bearer ", 0, 7)
                || !MessageDigest.isEqual(digest(auth.substring(7).trim()), tokenDigest)) {
            return reject(exchange, HttpStatus.UNAUTHORIZED, "unauthorized",
                    Text.of("Missing or invalid console token: run ~/relay/bin/agent.sh console on the Mac to open the console",
                            "控制台令牌缺失或不正确：在 Mac 上运行 ~/relay/bin/agent.sh console 打开控制台"));
        }
        exchange.getAttributes().put(AdminPrincipal.ATTR,
                new AdminPrincipal(System.getProperty("user.name", "local"), AdminPrincipal.ADMIN));
        return chain.filter(exchange);
    }

    private static boolean sameOrigin(String origin, ServerWebExchange exchange) {
        InetSocketAddress local = exchange.getRequest().getLocalAddress();
        int port = local == null ? -1 : local.getPort();
        for (String h : LOCAL_HOSTS) {
            if (origin.equalsIgnoreCase("http://" + h + ":" + port)) {
                return true;
            }
        }
        return false;
    }

    static String hostOnly(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return null;
        }
        String h = hostHeader.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end < 0 ? null : h.substring(0, end + 1);
        }
        int colon = h.indexOf(':');
        return colon < 0 ? h : h.substring(0, colon);
    }

    private static String loadOrCreateToken(Path file) {
        try {
            if (Files.isRegularFile(file)) {
                String t = Files.readString(file, StandardCharsets.US_ASCII).trim();
                if (t.length() >= 32) {
                    return t;
                }
            }
            Files.createDirectories(file.getParent());
            byte[] b = new byte[24];
            new SecureRandom().nextBytes(b);
            String token = HexFormat.of().formatHex(b);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.deleteIfExists(tmp);
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                // 先以 600 创建再写入，避免令牌短暂对其他用户可读
                Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            }
            Files.writeString(tmp, token + "\n", StandardCharsets.US_ASCII);
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            log.info("console token created: {}", file);
            return token;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read or create console token " + file, e);
        }
    }

    private static byte[] digest(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Mono<Void> reject(ServerWebExchange exchange, HttpStatus status, String code, Text text) {
        String message = text.in(Text.lang(exchange.getRequest()));
        var response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String json = "{\"error\":\"" + code + "\",\"message\":\"" + message + "\",\"details\":[]}";
        return response.writeWith(Mono.just(response.bufferFactory().wrap(json.getBytes(StandardCharsets.UTF_8))));
    }
}
