package com.relay.agent;

import com.relay.tls.TlsProperties;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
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

    private Sink sink = new Sink();

    private CertExpiry certExpiry = new CertExpiry();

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
