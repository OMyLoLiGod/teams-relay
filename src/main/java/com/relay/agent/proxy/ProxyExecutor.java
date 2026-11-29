package com.relay.agent.proxy;

import com.relay.admin.AuditBuffer;
import com.relay.agent.AgentProperties;
import com.relay.protocol.Frame;
import com.relay.protocol.FrameHeader;
import com.relay.protocol.FrameType;
import com.relay.tls.TlsSupport;
import com.relay.transport.Chunks;
import com.relay.transport.Headers;
import com.relay.transport.RelayConnection;
import io.netty.handler.timeout.ReadTimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.Http11SslContextSpec;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientRequest;

import java.security.KeyStore;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 执行 server 下发的转发请求。白名单在这里强制执行：server 只能指定路由名，不能指定任意 URL。
 */
@Slf4j
@Component
@Profile("agent")
public class ProxyExecutor {

    private static final Logger audit = LoggerFactory.getLogger("relay.audit");

    private final RouteStore routes;
    private final AuditBuffer auditBuffer;
    private final Map<String, AgentStream> streams = new ConcurrentHashMap<>();
    private final WebClient web;
    /** 当前生效的上游信任库说明（控制台展示用）。 */
    private final String trustDescription;

    public ProxyExecutor(AgentProperties props, RouteStore routes, AuditBuffer auditBuffer) {
        this.routes = routes;
        this.auditBuffer = auditBuffer;

        HttpClient http = HttpClient.create().followRedirect(false).compress(false);
        AgentProperties.UpstreamTls tls = props.getUpstreamTls();
        KeyStore effectiveTrust;
        String trustDescription;
        if (tls.isEnabled()) {
            String type = isBlank(tls.getTrustStoreType()) ? "PKCS12" : tls.getTrustStoreType();
            if (isBlank(tls.getTrustStore()) && !"KeychainStore".equalsIgnoreCase(type)) {
                throw new IllegalStateException("relay.agent.upstream-tls.enabled=true requires trust-store "
                        + "(or trust-store-type: KeychainStore)");
            }
            var tmf = TlsSupport.trustManagers(tls.getTrustStore(), tls.getTrustStorePassword(), type,
                    "relay.agent.upstream-tls");
            Http11SslContextSpec ssl = Http11SslContextSpec.forClient().configure(b -> b.trustManager(tmf));
            http = http.secure(spec -> spec.sslContext(ssl));
            effectiveTrust = TlsSupport.load(tls.getTrustStore(), tls.getTrustStorePassword(), type);
            trustDescription = "ONLY " + type + (isBlank(tls.getTrustStore()) ? "" : " " + tls.getTrustStore())
                    + " (upstream-tls.enabled=true, JDK cacerts not used)";
        } else {
            if (!isBlank(tls.getTrustStore()) || !isBlank(tls.getTrustStoreType())) {
                log.warn("relay.agent.upstream-tls.trust-store / trust-store-type are ignored because upstream-tls.enabled=false");
            }
            TlsSupport.TrustSource jvm = TlsSupport.jvmDefaultTrust();
            effectiveTrust = jvm.store();
            trustDescription = "JVM default " + jvm.description();
        }
        this.trustDescription = trustDescription;
        log.info("upstream TLS trust: {}", trustDescription);
        checkExpectedCa(effectiveTrust, tls.getExpectCaSubject(), trustDescription);
        this.web = WebClient.builder().clientConnector(new ReactorClientHttpConnector(http)).build();
    }

    private static void checkExpectedCa(KeyStore trust, String expected, String where) {
        if (isBlank(expected)) {
            return;
        }
        String needle = expected.toLowerCase();
        List<String> matches = TlsSupport.certificates(trust).stream()
                .map(c -> c.getSubjectX500Principal().getName())
                .filter(s -> s.toLowerCase().contains(needle))
                .toList();
        if (matches.isEmpty()) {
            log.error("expected CA '{}' NOT found in upstream trust store {} — HTTPS calls to internal platforms "
                    + "will fail with PKIX errors. Was the company root CA imported into the cacerts of THIS JDK ({})?",
                    expected, where, System.getProperty("java.home"));
        } else {
            log.info("expected CA '{}' found in upstream trust store: {}", expected, matches);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    public void onRequestStart(RelayConnection conn, FrameHeader h) {
        String id = h.getId();
        RoutePolicy route = routes.policy(h.getRoute());
        if (route == null) {
            reject(conn, h, 403, "route '" + h.getRoute() + "' is not in the agent whitelist");
            return;
        }
        Optional<String> denied = route.check(h.getMethod(), h.getPath());
        if (denied.isPresent()) {
            reject(conn, h, 403, denied.get());
            return;
        }
        long declared = contentLength(h.getHeaders());
        if (declared > route.getMaxRequestBody()) {
            reject(conn, h, 413, "request body " + declared + " bytes exceeds limit " + route.getMaxRequestBody());
            return;
        }
        if (!route.tryAcquire()) {
            reject(conn, h, 429, "too many concurrent requests on route '" + route.getName() + "'");
            return;
        }

        AgentStream stream = new AgentStream(id, conn);
        streams.put(id, stream);
        URI uri = route.target(h.getPath(), h.getQuery());
        HttpHeaders headers = route.outboundHeaders(h.getHeaders());
        long startedAt = System.nanoTime();
        AtomicLong respBytes = new AtomicLong();
        int[] status = {0};
        String[] errorMessage = {null};

        WebClient.RequestBodySpec spec = web.method(HttpMethod.valueOf(h.getMethod().toUpperCase()))
                .uri(uri)
                .headers(x -> x.addAll(headers))
                .httpRequest(req -> {
                    if (req.getNativeRequest() instanceof HttpClientRequest native_) {
                        native_.responseTimeout(route.getResponseTimeout());
                    }
                });

        WebClient.RequestHeadersSpec<?> ready = Boolean.TRUE.equals(h.getHasBody())
                ? spec.body(BodyInserters.fromDataBuffers(
                limit(stream.getRequestBody().flux(), route.getMaxRequestBody()).map(Chunks::wrap)))
                : spec;

        Flux<Frame> response = ready.exchangeToFlux(cr -> {
                    status[0] = cr.statusCode().value();
                    FrameHeader rh = FrameHeader.id(id)
                            .setStatus(status[0])
                            .setHeaders(Headers.toForwardable(cr.headers().asHttpHeaders()))
                            .setRewriteFrom(route.getBaseUrl())
                            .setRewriteLocation(route.isRewriteLocation())
                            .setRewriteBody(route.isRewriteBodyUrls());
                    Flux<byte[]> body = cr.bodyToFlux(DataBuffer.class)
                            .map(Chunks::toBytes)
                            .doOnNext(b -> respBytes.addAndGet(b.length))
                            .transform(Chunks::rechunk);
                    return Flux.concat(
                            Mono.just(Frame.of(FrameType.RESP_START, rh)),
                            Chunks.credited(body, stream.getResponseCredit(), FrameType.RESP_BODY, id),
                            Mono.just(Frame.of(FrameType.RESP_END, id)));
                })
                .onErrorResume(e -> {
                    if (e instanceof CancellationException) {
                        return Mono.empty();
                    }
                    int code = statusFor(e);
                    status[0] = code;
                    errorMessage[0] = rootMessage(e);
                    log.warn("upstream call failed route={} {} {}: {}", route.getName(), h.getMethod(), uri, rootMessage(e));
                    return Mono.just(Frame.error(id, code, rootMessage(e)));
                })
                .takeUntilOther(stream.cancelled())
                .doFinally(sig -> {
                    streams.remove(id);
                    route.release();
                    String outcome = stream.isCancelled() ? "CANCELLED"
                            : sig.name().equals("ON_COMPLETE") ? "DONE" : "ABORT(" + sig + ")";
                    long ms = (System.nanoTime() - startedAt) / 1_000_000;
                    audit.info("{} caller={} route={} {} {} status={} bytes={} ms={}",
                            outcome, h.getCaller(), route.getName(), h.getMethod(), h.getPath(), status[0], respBytes.get(), ms);
                    auditBuffer.add(outcome.equals("DONE") ? (status[0] >= 500 && errorMessage[0] != null ? "FAIL" : "OK")
                                    : outcome.startsWith("ABORT") ? "ABORT" : "CANCELLED",
                            h.getCaller(), route.getName(), h.getMethod(), h.getPath(), status[0], respBytes.get(), ms,
                            errorMessage[0] == null ? null : "upstream_error", errorMessage[0]);
                });

        conn.sendStream(response);
    }

    /** 控制台"连通性测试"的结果。不返回响应体。 */
    public record ProbeResult(boolean reachable, Integer status, String contentType, Long contentLength,
                              String location, long ms, String error, String url) {
    }

    /**
     * 从 Mac 直接请求一次上游（受同一套白名单约束，只允许 GET / HEAD），用来确认 DNS、TLS、认证是否正常。
     */
    public Mono<ProbeResult> probe(RoutePolicy route, String method, String path, String query) {
        String m = method == null ? "GET" : method.toUpperCase(java.util.Locale.ROOT);
        if (!m.equals("GET") && !m.equals("HEAD")) {
            return Mono.error(com.relay.admin.AdminException.badRequest(com.relay.admin.Text.of(
                    "The connectivity test only supports GET and HEAD", "连通性测试只支持 GET 和 HEAD"), null));
        }
        RoutePolicy.Decision d = route.explain(m, path);
        if (!d.allowed()) {
            return Mono.error(com.relay.admin.AdminException.badRequest(com.relay.admin.Text.of(
                    "The whitelist does not allow this request: " + d.reason(), "白名单不允许这个请求：" + d.reason()),
                    List.of(com.relay.admin.Text.raw(d.reason()))));
        }
        URI uri = route.target(path, query);
        long start = System.nanoTime();
        return web.method(HttpMethod.valueOf(m))
                .uri(uri)
                .headers(x -> x.addAll(route.outboundHeaders(Map.of())))
                .httpRequest(req -> {
                    if (req.getNativeRequest() instanceof HttpClientRequest native_) {
                        native_.responseTimeout(route.getResponseTimeout());
                    }
                })
                .exchangeToMono(cr -> Mono.just(new ProbeResult(true, cr.statusCode().value(),
                        cr.headers().contentType().map(Object::toString).orElse(null),
                        cr.headers().contentLength().isPresent() ? cr.headers().contentLength().getAsLong() : null,
                        cr.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION),
                        (System.nanoTime() - start) / 1_000_000, null, uri.toString())))
                .timeout(route.getResponseTimeout().plusSeconds(5))
                .onErrorResume(e -> !(e instanceof com.relay.admin.AdminException),
                        e -> Mono.just(new ProbeResult(false, null, null, null, null,
                                (System.nanoTime() - start) / 1_000_000, rootMessage(e), uri.toString())));
    }

    public String trustDescription() {
        return trustDescription;
    }

    public void onRequestBody(String id, byte[] chunk) {
        AgentStream s = streams.get(id);
        if (s != null) {
            s.getRequestBody().push(chunk);
        }
    }

    public void onRequestEnd(String id) {
        AgentStream s = streams.get(id);
        if (s != null) {
            s.getRequestBody().complete();
        }
    }

    public void onWindow(String id, long n) {
        AgentStream s = streams.get(id);
        if (s != null) {
            s.getResponseCredit().grant(n);
        }
    }

    public void onCancel(String id) {
        AgentStream s = streams.remove(id);
        if (s != null) {
            s.cancel();
        }
    }

    /** 连接断开：终止这条连接上所有进行中的上游调用。 */
    public void cancelAll(RelayConnection conn) {
        List<AgentStream> mine = streams.values().stream().filter(s -> s.getConnection() == conn).toList();
        mine.forEach(s -> {
            streams.remove(s.getId());
            s.cancel();
        });
        if (!mine.isEmpty()) {
            log.warn("cancelled {} in-flight proxy request(s) because the connection closed", mine.size());
        }
    }

    private void reject(RelayConnection conn, FrameHeader h, int status, String reason) {
        audit.info("DENY caller={} route={} {} {} status={} reason={}",
                h.getCaller(), h.getRoute(), h.getMethod(), h.getPath(), status, reason);
        auditBuffer.add(status == 403 ? "DENY" : "FAIL", h.getCaller(), h.getRoute(), h.getMethod(), h.getPath(),
                status, null, null, status == 403 ? "forbidden_by_agent" : "rejected", reason);
        conn.send(Frame.error(h.getId(), status, reason));
    }

    private static Flux<byte[]> limit(Flux<byte[]> body, long max) {
        AtomicLong total = new AtomicLong();
        return body.handle((b, sink) -> {
            if (total.addAndGet(b.length) > max) {
                sink.error(new BodyTooLargeException("request body exceeds limit " + max + " bytes"));
            } else {
                sink.next(b);
            }
        });
    }

    private static long contentLength(Map<String, List<String>> headers) {
        if (headers == null) {
            return -1;
        }
        for (var e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(HttpHeaders.CONTENT_LENGTH) && !e.getValue().isEmpty()) {
                try {
                    return Long.parseLong(e.getValue().getFirst().trim());
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
        }
        return -1;
    }

    static int statusFor(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof BodyTooLargeException) {
                return 413;
            }
            if (t instanceof ReadTimeoutException || t instanceof TimeoutException) {
                return 504;
            }
            if (t instanceof ConnectException || t instanceof UnknownHostException) {
                return 502;
            }
        }
        return 502;
    }

    static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String m = root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
        return root == e ? m : e.getClass().getSimpleName() + " <- " + m;
    }

    static class BodyTooLargeException extends RuntimeException {
        BodyTooLargeException(String m) {
            super(m);
        }
    }
}
