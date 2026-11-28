package com.relay.agent;

import com.relay.agent.sink.MessageSink;
import com.relay.protocol.RelayMessage;
import com.relay.tls.TlsProperties;
import com.relay.tls.TlsSupport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 定期检查 relay 用到的所有证书，快到期时写日志并发 Teams 提醒。
 * <ul>
 *   <li>agent 证书和证书链里的 CA（agent.p12）；</li>
 *   <li>agent truststore 里的 CA；</li>
 *   <li>server 证书和它的证书链（最近一次成功连接时 server 出示的）。</li>
 * </ul>
 * 提醒走 agent 本地的消息出口，不经过 server：证书已经过期、连不上 server 时也能发出。
 */
@Slf4j
@Component
@Profile("agent")
@RequiredArgsConstructor
public class CertExpiryMonitor implements SmartLifecycle {

    private static final Pattern TARGET = Pattern.compile("[A-Za-z0-9_.-]{1,100}");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z").withZone(ZoneId.systemDefault());

    private final AgentProperties props;
    private final MessageSink sink;
    private final AgentLink link;

    /** 证书指纹 -> 上次发提醒的时间。 */
    private final Map<String, Instant> lastAlert = new ConcurrentHashMap<>();
    private volatile Disposable task;

    /** 被检查的一张证书，以及它在哪里出现（用于提示怎么续期）。 */
    record Watched(X509Certificate cert, Role role) {
    }

    enum Role {
        AGENT("agent 客户端证书（Mac 上的 agent.p12）",
                "在保管 CA 的机器上，进入当初生成证书的目录（例如 ~/relay-ca）执行 ~/relay/scripts/gen-certs.sh renew-agent，"
                        + "用新的 agent.p12 替换 Mac 上的 ~/relay/certs/agent.p12，然后执行 ~/relay/bin/agent.sh restart"),
        SERVER("server 证书（Linux 上 botuser 的 ~/relay/certs/server.p12）",
                "在保管 CA 的机器上，进入当初生成证书的目录（例如 ~/relay-ca）执行 ~/relay/scripts/gen-certs.sh renew-server <server 主机名/IP>，"
                        + "替换 Linux 上的 ~/relay/certs/server.p12，然后以 botuser 执行 ~/relay/bin/server.sh restart"),
        CA("relay 自建 CA（两端的 truststore 和证书链）",
                "CA 到期后两端将无法互相认证。需要在新的空目录里执行 ~/relay/scripts/gen-certs.sh init <server 主机名/IP> 生成新的 CA 和全部证书，"
                        + "替换两端的 p12 和 truststore 后分别重启。");

        final String description;
        final String howToRenew;

        Role(String description, String howToRenew) {
            this.description = description;
            this.howToRenew = howToRenew;
        }
    }

    @Override
    public void start() {
        AgentProperties.CertExpiry cfg = props.getCertExpiry();
        String target = cfg.getAlertTarget();
        if (target != null && !target.isBlank() && !TARGET.matcher(target).matches()) {
            throw new IllegalStateException("relay.agent.cert-expiry.alert-target must match " + TARGET.pattern());
        }
        log.info("certificate expiry check every {} (warn < {}, critical < {}), Teams alerts: {}",
                cfg.getCheckInterval(), cfg.getWarnBefore(), cfg.getCriticalBefore(),
                isBlank(target) ? "off (log only)" : "target '" + target + "'");
        task = Flux.interval(cfg.getInitialDelay(), cfg.getCheckInterval(), Schedulers.boundedElastic())
                .subscribe(t -> {
                    try {
                        check();
                    } catch (RuntimeException e) {
                        log.error("certificate expiry check failed", e);
                    }
                });
    }

    void check() {
        AgentProperties.CertExpiry cfg = props.getCertExpiry();
        Instant now = Instant.now();
        for (Watched w : collect().values()) {
            Instant notAfter = w.cert().getNotAfter().toInstant();
            Duration left = Duration.between(now, notAfter);
            if (left.compareTo(cfg.getWarnBefore()) >= 0) {
                continue;
            }
            boolean critical = left.compareTo(cfg.getCriticalBefore()) < 0;
            String cn = TlsSupport.commonName(w.cert());
            String remaining = left.isNegative()
                    ? "已过期 " + (-left.toDays()) + " 天"
                    : "剩余 " + left.toDays() + " 天";
            if (critical) {
                log.error("certificate '{}' ({}) expires {} — {}", cn, w.role(), TIME.format(notAfter), remaining);
            } else {
                log.warn("certificate '{}' ({}) expires {} — {}", cn, w.role(), TIME.format(notAfter), remaining);
            }
            alert(w, cn, notAfter, remaining, critical, now);
        }
    }

    private void alert(Watched w, String cn, Instant notAfter, String remaining, boolean critical, Instant now) {
        AgentProperties.CertExpiry cfg = props.getCertExpiry();
        if (isBlank(cfg.getAlertTarget())) {
            return;
        }
        String fp = TlsSupport.fingerprint(w.cert());
        Instant last = lastAlert.get(fp);
        if (last != null && Duration.between(last, now).compareTo(cfg.getRepeatEvery()) < 0) {
            return;
        }
        String text = String.join("\n",
                "证书：CN=" + cn,
                "用途：" + w.role().description,
                "到期时间：" + TIME.format(notAfter) + "（" + remaining + "）",
                "处理：" + w.role().howToRenew,
                "详见项目文档 docs/mtls.md 的「续期」一节。");
        RelayMessage msg = RelayMessage.builder()
                // 去重只在内存里（repeat-every）：agent 重启后会立即再提醒一次
                .id("cert-expiry-" + fp.substring(0, 16) + "-" + LocalDate.now(ZoneId.systemDefault()))
                .caller("relay-agent")
                .target(cfg.getAlertTarget())
                .title((critical ? "【紧急】" : "") + "relay 证书即将过期：" + cn + "（" + remaining + "）")
                .text(text)
                .level(critical ? "error" : "warning")
                .createdAt(now)
                .build();
        try {
            sink.deliver(msg).block(Duration.ofSeconds(60));
            lastAlert.put(fp, now);
            log.info("certificate expiry alert for '{}' sent to Teams target '{}'", cn, cfg.getAlertTarget());
        } catch (RuntimeException e) {
            log.warn("could not send certificate expiry alert for '{}': {}", cn, e.toString());
        }
    }

    /** 收集所有要检查的证书，按指纹去重（同一张 CA 会在多个地方出现）。 */
    Map<String, Watched> collect() {
        Map<String, Watched> out = new LinkedHashMap<>();
        TlsProperties tls = props.getTls();
        try {
            for (X509Certificate c : TlsSupport.certificates(
                    TlsSupport.load(tls.getKeyStore(), tls.getKeyStorePassword(), tls.getKeyStoreType()))) {
                put(out, c, TlsSupport.isCa(c) ? Role.CA : Role.AGENT);
            }
            for (X509Certificate c : TlsSupport.certificates(
                    TlsSupport.load(tls.getTrustStore(), tls.getTrustStorePassword(), tls.getTrustStoreType()))) {
                put(out, c, Role.CA);
            }
        } catch (RuntimeException e) {
            log.warn("cannot read agent key/trust store for expiry check: {}", e.getMessage());
        }
        List<X509Certificate> serverChain = link.lastServerChain();
        for (X509Certificate c : serverChain) {
            put(out, c, TlsSupport.isCa(c) ? Role.CA : Role.SERVER);
        }
        if (serverChain.isEmpty()) {
            log.info("server certificate not checked yet (agent has never connected to the server)");
        }
        return out;
    }

    private static void put(Map<String, Watched> out, X509Certificate c, Role role) {
        out.putIfAbsent(TlsSupport.fingerprint(c), new Watched(c, role));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    @Override
    public void stop() {
        if (task != null) {
            task.dispose();
            task = null;
        }
    }

    @Override
    public boolean isRunning() {
        return task != null;
    }
}
