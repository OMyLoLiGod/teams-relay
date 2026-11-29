package com.relay.agent;

import com.relay.agent.proxy.ProxyExecutor;
import com.relay.agent.proxy.RouteStore;
import com.relay.agent.sink.MessageSink;
import com.relay.protocol.Frame;
import com.relay.protocol.FrameHeader;
import com.relay.protocol.FrameType;
import com.relay.protocol.Protocol;
import com.relay.protocol.RelayMessage;
import com.relay.tls.TlsSupport;
import com.relay.transport.RelayConnection;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.Http11SslContextSpec;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.WebsocketClientSpec;
import reactor.netty.http.websocket.WebsocketInbound;
import reactor.netty.http.websocket.WebsocketOutbound;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * agent 主循环：主动连接 server（mTLS），断线后指数退避重连；分发收到的帧。
 */
@Slf4j
@Component
@Profile("agent")
@RequiredArgsConstructor
public class AgentLink implements SmartLifecycle {

    private static final Duration STABLE_CONNECTION = Duration.ofSeconds(60);

    private final AgentProperties props;
    private final ProxyExecutor proxy;
    private final MessageSink sink;
    private final RouteStore routes;

    /** 连接状态（控制台展示用）。 */
    public record LinkState(boolean connected, String serverUrl, Instant connectedAt, Instant lastDisconnectAt,
                            String lastDisconnectReason, Instant lastErrorAt, String lastError) {
    }

    private volatile Instant connectedAt;
    private volatile Instant lastDisconnectAt;
    private volatile String lastDisconnectReason;
    private volatile Instant lastErrorAt;
    private volatile String lastError;

    /** 最近送达的消息 id，用于去重（ACK 丢失后 server 重发）。 */
    private final Map<String, Boolean> delivered = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 10_000;
        }
    });

    private volatile boolean running;
    private volatile RelayConnection current;
    /** 最近一次成功连接时 server 出示的证书链（证书到期监控用）。 */
    private volatile List<X509Certificate> lastServerChain = List.of();
    private volatile long connectedAtNanos;
    private Duration backoff;
    private HttpClient client;
    private InstanceLock lock;
    private Disposable loop;
    private Disposable statusTicker;
    private final CountDownLatch stopLatch = new CountDownLatch(1);

    @Override
    public void start() {
        String url = props.getServerUrl();
        if (url == null || !url.startsWith("wss://")) {
            throw new IllegalStateException("relay.agent.server-url must be a wss:// URL, got: " + url);
        }
        lock = InstanceLock.acquire(Path.of(props.getLockFile()));

        var kmf = TlsSupport.keyManagers(props.getTls(), "relay.agent.tls");
        var tmf = TlsSupport.trustManagers(props.getTls(), "relay.agent.tls");
        Http11SslContextSpec ssl = Http11SslContextSpec.forClient()
                .configure(b -> b.keyManager(kmf).trustManager(tmf).protocols("TLSv1.3", "TLSv1.2"));
        client = HttpClient.create().secure(spec -> spec.sslContext(ssl));

        // agent 不监听端口，没有非守护线程会让 JVM 立即退出
        Thread keepAlive = new Thread(() -> {
            try {
                stopLatch.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "relay-agent-keepalive");
        keepAlive.setDaemon(false);
        keepAlive.start();

        running = true;
        backoff = props.getReconnectMin();
        loop = Mono.defer(this::connectOnce)
                .onErrorResume(e -> {
                    lastErrorAt = Instant.now();
                    lastError = rootCause(e);
                    log.warn("connection to {} failed: {}", url, rootCause(e));
                    return Mono.empty();
                })
                .then(Mono.defer(() -> {
                    Duration d = nextDelay();
                    log.info("reconnecting in {}s", d.toSeconds() == 0 ? "<1" : d.toSeconds());
                    return Mono.delay(d);
                }))
                .repeat(() -> running)
                .subscribe();

        routes.onChange(this::reportStatus);
        Duration interval = props.getSink().getOnedrive().getCheckInterval();
        statusTicker = Flux.interval(interval, interval).subscribe(t -> reportStatus());
    }

    private Mono<Void> connectOnce() {
        log.info("connecting to {}", props.getServerUrl());
        connectedAtNanos = 0;
        return client.websocket(WebsocketClientSpec.builder().maxFramePayloadLength(Protocol.MAX_FRAME_BYTES).build())
                .uri(props.getServerUrl())
                .handle(this::session)
                .then();
    }

    private Mono<Void> session(WebsocketInbound in, WebsocketOutbound out) {
        X509Certificate peer = TlsSupport.peerCertificate(in);
        String cn = TlsSupport.commonName(peer);
        String expected = props.getExpectedServerCn();
        if (expected != null && !expected.isBlank() && !expected.equals(cn)) {
            return Mono.error(new IllegalStateException(
                    "server certificate CN '" + cn + "' does not match expected '" + expected + "'"));
        }
        TlsSupport.warnIfExpiringSoon(peer, "server");
        lastServerChain = TlsSupport.peerCertificateChain(in);
        saveServerChain(lastServerChain);

        RelayConnection conn = new RelayConnection("server " + props.getServerUrl());
        current = conn;
        connectedAtNanos = System.nanoTime();
        conn.send(Frame.of(FrameType.HELLO, new FrameHeader()
                .setProtocol(Protocol.VERSION)
                .setAgentVersion(version())));
        return conn.run(in, out, f -> onFrame(conn, f))
                .doFinally(sig -> {
                    proxy.cancelAll(conn);
                    if (current == conn) {
                        current = null;
                        connectedAt = null;
                        lastDisconnectAt = Instant.now();
                        lastDisconnectReason = conn.getCloseReason() == null ? "connection lost (" + sig + ")" : conn.getCloseReason();
                    }
                    log.warn("disconnected from server: {}",
                            conn.getCloseReason() == null ? "connection lost (" + sig + ")" : conn.getCloseReason());
                });
    }

    private Duration nextDelay() {
        long lived = connectedAtNanos == 0 ? 0 : System.nanoTime() - connectedAtNanos;
        if (lived > STABLE_CONNECTION.toNanos()) {
            backoff = props.getReconnectMin();
        } else {
            Duration doubled = backoff.multipliedBy(2);
            backoff = doubled.compareTo(props.getReconnectMax()) > 0 ? props.getReconnectMax() : doubled;
        }
        return backoff;
    }

    private void onFrame(RelayConnection conn, Frame f) {
        FrameHeader h = f.header();
        switch (f.type()) {
            case HELLO_OK -> {
                connectedAt = Instant.now();
                lastError = null;
                log.info("connected to server {} (protocol {})", props.getServerUrl(), h.getProtocol());
                reportStatus();
            }
            case REQ_START -> proxy.onRequestStart(conn, h);
            case REQ_BODY -> proxy.onRequestBody(h.getId(), f.payload());
            case REQ_END -> proxy.onRequestEnd(h.getId());
            case CANCEL, ERROR -> proxy.onCancel(h.getId());
            case WINDOW -> proxy.onWindow(h.getId(), h.getN());
            case MSG -> deliver(conn, h);
            default -> log.warn("unexpected frame from server: {}", f.type());
        }
    }

    private void deliver(RelayConnection conn, FrameHeader h) {
        String id = h.getId();
        RelayMessage m = h.getMsg();
        if (m == null) {
            ack(conn, id, false, "MSG frame without message body");
            return;
        }
        if (delivered.containsKey(id)) {
            log.info("message id={} already delivered, acking duplicate", id);
            ack(conn, id, true, null);
            return;
        }
        sink.deliver(m).subscribe(
                null,
                e -> {
                    log.warn("delivering message id={} failed: {}", id, e.toString());
                    ack(conn, id, false, e.toString());
                },
                () -> {
                    delivered.put(id, Boolean.TRUE);
                    ack(conn, id, true, null);
                });
    }

    private void ack(RelayConnection conn, String id, boolean ok, String error) {
        conn.send(Frame.of(FrameType.MSG_ACK, FrameHeader.id(id).setOk(ok).setError(error)));
    }

    /** 上报 OneDrive 积压情况和白名单摘要（定时、连上时、白名单修改后）。 */
    private void reportStatus() {
        RelayConnection conn = current;
        if (conn == null) {
            return;
        }
        MessageSink.OutboxStatus st = sink.status();
        FrameHeader h = new FrameHeader()
                .setRouteSummaries(routes.summaries())
                .setRoutesSource(routes.managedByFile() ? "routes.yml" : "agent.yml");
        if (st != null) {
            h.setStuckFiles(st.stuckFiles()).setOldestStuckSeconds(st.oldestStuckSeconds());
        }
        conn.send(Frame.of(FrameType.AGENT_STATUS, h));
    }

    public LinkState state() {
        return new LinkState(current != null && connectedAt != null, props.getServerUrl(), connectedAt,
                lastDisconnectAt, lastDisconnectReason, lastErrorAt, lastError);
    }

    /**
     * 最近一次成功连接时 server 出示的证书链。本次启动还没连上时，读上次缓存到磁盘的副本，
     * 这样 server 证书过期导致连不上时，到期提醒仍然能覆盖 server 证书。
     */
    public List<X509Certificate> lastServerChain() {
        if (!lastServerChain.isEmpty()) {
            return lastServerChain;
        }
        Path file = serverChainFile();
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try (InputStream in = Files.newInputStream(file)) {
            List<X509Certificate> out = new java.util.ArrayList<>();
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                if (c instanceof X509Certificate x) {
                    out.add(x);
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("cannot read cached server certificate chain {}: {}", file, e.toString());
            return List.of();
        }
    }

    private Path serverChainFile() {
        Path lockDir = Path.of(props.getLockFile()).toAbsolutePath().getParent();
        return lockDir.resolve("server-chain.pem");
    }

    private void saveServerChain(List<X509Certificate> chain) {
        if (chain.isEmpty()) {
            return;
        }
        Path file = serverChainFile();
        try {
            StringBuilder pem = new StringBuilder();
            Base64.Encoder b64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII));
            for (X509Certificate c : chain) {
                pem.append("-----BEGIN CERTIFICATE-----\n")
                        .append(b64.encodeToString(c.getEncoded()))
                        .append("\n-----END CERTIFICATE-----\n");
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, pem, StandardCharsets.US_ASCII);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.warn("cannot cache server certificate chain to {}: {}", file, e.toString());
        }
    }

    private static String version() {
        String v = AgentLink.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    @Override
    public void stop() {
        running = false;
        if (statusTicker != null) {
            statusTicker.dispose();
        }
        if (loop != null) {
            loop.dispose();
        }
        RelayConnection conn = current;
        if (conn != null) {
            conn.close("agent shutting down");
        }
        if (lock != null) {
            lock.close();
        }
        stopLatch.countDown();
        log.info("agent stopped");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private static String rootCause(Throwable e) {
        Throwable r = e;
        while (r.getCause() != null && r.getCause() != r) {
            r = r.getCause();
        }
        return r == e ? e.toString() : e.getClass().getSimpleName() + " <- " + r;
    }
}
