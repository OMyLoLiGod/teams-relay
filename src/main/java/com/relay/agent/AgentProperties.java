package com.relay.agent;

import com.relay.tls.TlsProperties;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Data
@ConfigurationProperties("relay.agent")
public class AgentProperties {

    /** 例如 wss://linux-host.company.com:8443/agent （主机名必须在 server 证书 SAN 里）。 */
    private String serverUrl;
    /** agent.p12 + truststore.p12。 */
    private TlsProperties tls = new TlsProperties();
    /** 额外校验 server 证书 CN；留空则只做 CA + 主机名校验。 */
    private String expectedServerCn = "relay-server";

    private Duration reconnectMin = Duration.ofSeconds(1);
    private Duration reconnectMax = Duration.ofSeconds(60);

    /** 防止同一台机器上启动两个 agent。 */
    private String lockFile = System.getProperty("user.home") + "/.relay/agent.lock";

    /** agent 调用内部 API 时使用的信任库。留空 = JVM 默认（cacerts）。macOS 可用 type=KeychainStore 读取系统钥匙串。 */
    private UpstreamTls upstreamTls = new UpstreamTls();

    /** 白名单：只有这里定义的路由可以被转发。key 就是 /proxy/{route} 中的 route。 */
    private Map<String, Route> routes = new LinkedHashMap<>();

    private Sink sink = new Sink();

    private CertExpiry certExpiry = new CertExpiry();

    private Console console = new Console();

    /**
     * Mac 本机的管理控制台（http://127.0.0.1:8090/admin/）。只允许监听回环地址。
     * 关闭：spring.main.web-application-type=none。
     */
    @Data
    public static class Console {
        /**
         * 由控制台维护的白名单文件（相对路径相对于启动目录，即 ~/relay）。
         * 文件存在时，白名单以它为准，agent.yml 里的 relay.agent.routes 不再生效。
         */
        private String routesFile = "routes.yml";
        private String historyDir = "config-history";
        private int historyKeep = 20;
        /** 控制台访问令牌（首次启动时随机生成，权限 600）。bin/agent.sh console 会读取它并打开控制台。 */
        private String tokenFile = System.getProperty("user.home") + "/.relay/console-token";
    }

    /**
     * 证书到期提醒。检查范围：agent.p12（含证书链里的 CA）、agent 的 truststore、连接时 server 出示的证书链。
     * 提醒通过 agent 本地的消息出口（OneDrive / webhook）直接发往 Teams，不经过 server，所以证书过期、连不上 server 时也能发出。
     */
    @Data
    public static class CertExpiry {
        /** Teams 群（Power Automate Flow / webhook 里的 target）。留空则只写日志。 */
        private String alertTarget;
        /** 剩余有效期少于这个值开始提醒（warning）。 */
        private Duration warnBefore = Duration.ofDays(30);
        /** 剩余有效期少于这个值（或已过期）提醒级别升为 error。 */
        private Duration criticalBefore = Duration.ofDays(7);
        private Duration checkInterval = Duration.ofHours(12);
        /** 同一张证书两次提醒之间的最小间隔。 */
        private Duration repeatEvery = Duration.ofHours(24);
        /** 启动后多久做第一次检查（等连接建立，拿到 server 的证书链）。 */
        private Duration initialDelay = Duration.ofMinutes(1);
    }

    /**
     * agent 调用内部平台（HTTPS）时信任哪些证书。
     * enabled=false（默认）：用运行 agent 的 JDK 自带的信任库（$JAVA_HOME/lib/security/cacerts，
     * 或 -Djavax.net.ssl.trustStore 指定的文件）。公司根 CA 已经导入这个 JDK 的 cacerts 时用这个。
     * enabled=true：只信任下面 trust-store 指定的证书（JDK 自带的公网 CA 不再被信任）。
     */
    @Data
    public static class UpstreamTls {
        private boolean enabled = false;
        /**
         * 可选：启动时检查当前生效的信任库里有没有 subject 包含这段文字的证书（不区分大小写），
         * 例如 "Company Root CA"。找不到就打 ERROR 日志（常见原因：CA 导进了另一个 JDK 的 cacerts）。
         */
        private String expectCaSubject;
        private String trustStore;
        private String trustStorePassword;
        private String trustStoreType;
    }

    @Data
    public static class Route {
        /** 上游地址，例如 https://jenkins.internal.company.com（可带路径前缀）。 */
        private String baseUrl;
        /** 允许的方法，默认只读。 */
        private List<String> allowMethods = new ArrayList<>(List.of("GET", "HEAD"));
        /** 非空时，路径必须匹配其中之一（Spring PathPattern，大小写不敏感）。 */
        private List<String> allowPaths = new ArrayList<>();
        /** 匹配到任何一个就拒绝，优先于 allowPaths。 */
        private List<String> denyPaths = new ArrayList<>();
        /**
         * 按方法限定路径：列在这里的方法只能用于对应的路径。例如只读场景下
         * {@code POST: [/api/tokens/authenticate]} 表示 POST 只允许用来换 token，其他路径一律只能 GET/HEAD。
         * 这里的方法必须同时出现在 allowMethods 里。
         */
        private Map<String, List<String>> methodPaths = new LinkedHashMap<>();
        /** 转发前移除的请求头（例如在 agent 侧注入凭证时移除调用方的 Authorization）。 */
        private List<String> stripHeaders = new ArrayList<>();
        /** 转发前设置/覆盖的请求头，值可以用 ${ENV_VAR} 引用环境变量。 */
        private Map<String, String> injectHeaders = new LinkedHashMap<>();
        /** 把响应 Location 头中的上游地址改写为代理地址。 */
        private boolean rewriteLocation = true;
        /** 把 JSON 响应体中的上游绝对地址改写为代理地址（Blackduck/Jenkins 的链接字段）。 */
        private boolean rewriteBodyUrls = false;
        /** 等待上游响应头的超时。 */
        private Duration responseTimeout = Duration.ofSeconds(60);
        private DataSize maxRequestBody = DataSize.ofMegabytes(100);
        /** 该路由同时进行的请求数上限，超出返回 429。 */
        private int maxConcurrent = 16;
    }

    @Data
    public static class Sink {
        /** onedrive | webhook | log */
        private String type = "onedrive";
        private OneDrive onedrive = new OneDrive();
        private Webhook webhook = new Webhook();
    }

    @Data
    public static class OneDrive {
        /** 例如 /Users/me/Library/CloudStorage/OneDrive-Company/teams-outbox */
        private String outboxDir;
        /**
         * 临时文件目录，必须在 OneDrive 同步目录之外、且与 outbox 在同一个磁盘卷上。
         * 文件先完整写在这里，再移动进 outbox，这样 OneDrive 看到的永远是"新建了一个完整的 .json"，
         * 不会出现先同步了 .tmp、再在云端变成重命名（Power Automate 的"文件创建"触发器不认重命名）的情况。
         */
        private String tmpDir = System.getProperty("user.home") + "/.relay/outbox-tmp";
        /** 文件超过这个时间还没被 Power Automate 处理（删除），就告警。 */
        private Duration stuckAlert = Duration.ofMinutes(10);
        private Duration checkInterval = Duration.ofMinutes(1);
    }

    @Data
    public static class Webhook {
        /** target -> Teams Workflow webhook URL。 */
        private Map<String, String> targets = new LinkedHashMap<>();
        /** 找不到 target 时使用；留空则这类消息投递失败。 */
        private String defaultUrl;
        private Duration timeout = Duration.ofSeconds(30);
    }
}
