package com.relay.server.agent;

import com.relay.protocol.Protocol;
import com.relay.server.ServerProperties;
import com.relay.tls.TlsSupport;
import io.netty.handler.ssl.ClientAuth;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.reactivestreams.Publisher;
import reactor.netty.DisposableServer;
import reactor.netty.http.Http11SslContextSpec;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;
import reactor.netty.http.server.WebsocketServerSpec;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import java.security.cert.X509Certificate;

/**
 * agent 专用的监听端口：强制 mTLS（只信任自建 CA），并校验客户端证书 CN。
 * 和对本机服务开放的 HTTP API（127.0.0.1:8080）是两个独立端口。
 */
@Slf4j
@Component
@Profile("server")
@RequiredArgsConstructor
public class AgentListener implements SmartLifecycle {

    private final ServerProperties props;
    private final AgentHub hub;
    private volatile DisposableServer server;

    @Override
    public void start() {
        ServerProperties.AgentListener cfg = props.getAgentListener();
        KeyManagerFactory kmf = TlsSupport.keyManagers(cfg.getTls(), "relay.server.agent-listener.tls");
        TrustManagerFactory tmf = TlsSupport.trustManagers(cfg.getTls(), "relay.server.agent-listener.tls");

        Http11SslContextSpec ssl = Http11SslContextSpec.forServer(kmf)
                .configure(b -> b.trustManager(tmf)
                        .clientAuth(ClientAuth.REQUIRE)
                        .protocols("TLSv1.3", "TLSv1.2"));

        server = HttpServer.create()
                .host(cfg.getHost())
                .port(cfg.getPort())
                .secure(spec -> spec.sslContext(ssl))
                .route(routes -> routes.get(cfg.getPath(), this::upgrade))
                .bindNow();
        log.info("agent listener (mTLS) on {}:{}{} — accepting client CN '{}'",
                cfg.getHost(), server.port(), cfg.getPath(), cfg.getAllowedCn());
    }

    private Publisher<Void> upgrade(HttpServerRequest req, HttpServerResponse res) {
        X509Certificate peer = TlsSupport.peerCertificate(req);
        String cn = TlsSupport.commonName(peer);
        String remote = String.valueOf(req.remoteAddress());
        if (cn == null || !cn.equals(props.getAgentListener().getAllowedCn())) {
            log.warn("rejected agent connection from {}: client certificate CN '{}' is not allowed", remote, cn);
            return res.status(403).send();
        }
        TlsSupport.warnIfExpiringSoon(peer, "agent");
        java.util.List<X509Certificate> chain = TlsSupport.peerCertificateChain(req);
        return res.sendWebsocket((in, out) -> hub.attach(in, out, cn, remote, chain),
                WebsocketServerSpec.builder().maxFramePayloadLength(Protocol.MAX_FRAME_BYTES).build());
    }

    @Override
    public void stop() {
        if (server != null) {
            server.disposeNow();
            server = null;
        }
    }

    @Override
    public boolean isRunning() {
        return server != null;
    }
}
