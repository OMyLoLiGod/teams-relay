package com.relay.server;

import com.relay.tls.TlsProperties;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Data
@ConfigurationProperties("relay.server")
public class ServerProperties {

    private AgentListener agentListener = new AgentListener();
    private List<Caller> callers = new ArrayList<>();
    private Proxy proxy = new Proxy();
    private Messages messages = new Messages();
    private Admin admin = new Admin();

    /**
     * 管理页面（/admin/）。没有配置任何 users 时，管理页面和 /admin/api/** 全部返回 404。
     */
    @Data
    public static class Admin {
        private List<AdminUser> users = new ArrayList<>();
        /**
         * 由管理页面维护的调用方文件（相对路径相对于启动目录，即 ~/relay）。
         * 文件存在时，调用方以它为准，server.yml 里的 relay.server.callers 不再生效。
         */
        private String callersFile = "callers.yml";
        /** 历史版本和变更记录的目录。 */
        private String historyDir = "config-history";
        private int historyKeep = 20;
    }

    @Data
    public static class AdminUser {
        private String name;
        /** 令牌的 SHA-256（hex），和 token 二选一。 */
        private String tokenSha256;
        private String token;
        /** admin：可以修改调用方；viewer：只读。 */
        private String role = "admin";
    }

    /** 给 Mac agent 用的 mTLS WebSocket 监听端口（与对本机服务的 HTTP API 端口分开）。 */
    @Data
    public static class AgentListener {
        private String host = "0.0.0.0";
        private int port = 8443;
        private String path = "/agent";
        /** 只接受这个 CN 的客户端证书。 */
        private String allowedCn = "relay-agent";
        private TlsProperties tls = new TlsProperties();
    }

    /** 允许调用本服务的本机服务。 */
    @Data
    public static class Caller {
        private String name;
        /** 说明（哪个服务、负责人），只用于展示。 */
        private String description;
        /** 明文令牌（建议用环境变量注入），和 tokenSha256 二选一。 */
        private String token;
        /** 令牌的 SHA-256（hex）：echo -n 'token' | sha256sum */
        private String tokenSha256;
        /** 允许访问的转发路由名，"*" 表示全部。默认不允许任何转发。 */
        private List<String> routes = new ArrayList<>();
        /** 是否允许发送 Teams 消息。 */
        private boolean messages = true;

        public boolean allowsRoute(String route) {
            return routes.contains("*") || routes.contains(route);
        }
    }

    @Data
    public static class Proxy {
        /** 等待 agent 返回响应头的最长时间（之后的 body 传输不受此限制）。 */
        private Duration responseTimeout = Duration.ofMinutes(5);
        /** 开启 body URL 改写时，允许缓冲的最大响应体。 */
        private DataSize rewriteMaxBody = DataSize.ofMegabytes(32);
    }

    /** 消息队列在内存中：server 重启会丢失未送达的消息。 */
    @Data
    public static class Messages {
        /** 队列中（未送达）消息上限，超出返回 429。 */
        private int maxQueued = 10_000;
        /** 超过这个时间仍未送达就标记 EXPIRED，不再发送。 */
        private Duration ttl = Duration.ofHours(24);
        /** 发给 agent 后等待 ACK 的时间，超时重新排队。 */
        private Duration ackTimeout = Duration.ofSeconds(60);
        /** agent 写入失败后的最大重试次数。 */
        private int maxAttempts = 10;
        /** 同时在途（已发给 agent 未 ACK）的消息数。 */
        private int maxInflight = 20;
        /** 已完结消息（DELIVERED/FAILED/EXPIRED）在内存里保留多久（供状态查询），之后删除。 */
        private Duration retention = Duration.ofHours(1);
        private int maxTextLength = 20_000;
    }
}
