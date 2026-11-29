package com.relay.server.proxy;

import com.relay.admin.AuditBuffer;
import com.relay.protocol.Frame;
import com.relay.protocol.FrameHeader;
import com.relay.protocol.FrameType;
import com.relay.server.CallerAuthFilter;
import com.relay.server.ServerProperties;
import com.relay.server.ServerProperties.Caller;
import com.relay.server.agent.AgentHub;
import com.relay.server.agent.AgentSession;
import com.relay.server.agent.RelayExceptions.AgentErrorException;
import com.relay.server.agent.RelayExceptions.AgentUnavailableException;
import com.relay.server.agent.ServerStream;
import com.relay.transport.Chunks;
import com.relay.transport.Headers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * 调用方：  {METHOD} http://127.0.0.1:8080/proxy/{route}/{path}?{query}
 * 转发为：  agent 上 relay.agent.routes.{route}.base-url + /{path}?{query}
 * 状态码、响应头、响应体原样返回。转发链路自身的错误返回 JSON：{"error": ..., "message": ...}
 */
@Slf4j
@Component
@Profile("server")
@RequiredArgsConstructor
public class ProxyHandler {

    private static final Logger audit = LoggerFactory.getLogger("relay.audit");
    private static final Pattern ROUTE_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final String PREFIX = "/proxy/";

    private final AgentHub hub;
    private final ServerProperties props;
    private final AuditBuffer auditBuffer;

    public Mono<ServerResponse> handle(ServerRequest request) {
        Caller caller = request.exchange().getAttribute(CallerAuthFilter.CALLER_ATTR);
        URI uri = request.uri();
        String rest = uri.getRawPath().substring(PREFIX.length());
        int slash = rest.indexOf('/');
        String route = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "/" : rest.substring(slash);
        String method = request.method().name();

        if (!ROUTE_NAME.matcher(route).matches()) {
            return error(404, "unknown_route", "invalid route name");
        }
        if (caller == null || !caller.allowsRoute(route)) {
            audit.info("DENY caller={} route={} {} {} reason=caller-not-allowed", name(caller), route, method, path);
            auditBuffer.add("DENY", name(caller), route, method, path, 403, null, null, "forbidden",
                    "caller is not allowed to use this route");
            return error(403, "forbidden", "caller is not allowed to use route '" + route + "'");
        }
        AgentSession session = hub.active().orElse(null);
        if (session == null) {
            auditBuffer.add("FAIL", name(caller), route, method, path, 503, null, null, "agent_unavailable",
                    "Mac agent is not connected");
            return error(503, "agent_unavailable", "Mac agent is not connected");
        }

        String id = UUID.randomUUID().toString();
        HttpHeaders inHeaders = request.headers().asHttpHeaders();
        boolean hasBody = inHeaders.getContentLength() > 0 || inHeaders.containsHeader(HttpHeaders.TRANSFER_ENCODING);

        FrameHeader start = FrameHeader.id(id)
                .setRoute(route)
                .setMethod(method)
                .setPath(path)
                .setQuery(uri.getRawQuery())
                .setHeaders(Headers.toForwardable(inHeaders))
                .setHasBody(hasBody)
                .setCaller(name(caller));

        ServerStream stream = session.openStream(id);
        long startedAt = System.nanoTime();

        Flux<Frame> body = hasBody
                ? Chunks.credited(request.bodyToFlux(DataBuffer.class).map(Chunks::toBytes).transform(Chunks::rechunk),
                stream.getRequestCredit(), FrameType.REQ_BODY, id)
                : Flux.empty();

        Flux<Frame> outbound = Flux.concat(Mono.just(Frame.of(FrameType.REQ_START, start)), body,
                        Mono.just(Frame.of(FrameType.REQ_END, id)))
                .takeUntilOther(stream.done())
                .onErrorResume(e -> {
                    if (!(e instanceof CancellationException)) {
                        log.warn("request body upload failed id={}: {}", id, e.toString());
                        stream.cancel();
                    }
                    return Mono.empty();
                });
        session.connection().sendStream(outbound);

        String proxyBase = uri.getScheme() + "://" + uri.getRawAuthority() + PREFIX + route;

        return stream.responseStart()
                .timeout(props.getProxy().getResponseTimeout())
                .flatMap(rh -> respond(stream, rh, proxyBase, caller, route, method, path, startedAt))
                .onErrorResume(e -> {
                    stream.cancel();
                    return failure(e, caller, route, method, path, startedAt);
                })
                .doOnCancel(stream::cancel);
    }

    private Mono<ServerResponse> respond(ServerStream stream, FrameHeader rh, String proxyBase, Caller caller,
                                         String route, String method, String path, long startedAt) {
        int status = rh.getStatus() == null ? 502 : rh.getStatus();
        HttpHeaders headers = Headers.toHttpHeaders(rh.getHeaders());
        String from = trimSlash(rh.getRewriteFrom());

        if (Boolean.TRUE.equals(rh.getRewriteLocation()) && from != null) {
            String rewritten = rewriteLocation(headers.getFirst(HttpHeaders.LOCATION), from, proxyBase);
            if (rewritten != null) {
                headers.set(HttpHeaders.LOCATION, rewritten);
            }
        }

        boolean rewriteBody = Boolean.TRUE.equals(rh.getRewriteBody()) && from != null
                && isJson(headers.getFirst(HttpHeaders.CONTENT_TYPE))
                && headers.getFirst(HttpHeaders.CONTENT_ENCODING) == null;

        if (rewriteBody) {
            long limit = props.getProxy().getRewriteMaxBody().toBytes();
            return aggregate(stream.getResponseBody().flux(), limit)
                    .map(bytes -> rewriteUrls(bytes, from, proxyBase))
                    .flatMap(bytes -> {
                        headers.setContentLength(bytes.length);
                        audit.info("OK caller={} route={} {} {} status={} bytes={} ms={} (body rewritten)",
                                name(caller), route, method, path, status, bytes.length, ms(startedAt));
                        auditBuffer.add("OK", name(caller), route, method, path, status, (long) bytes.length,
                                ms(startedAt), null, "body rewritten");
                        return ServerResponse.status(HttpStatusCode.valueOf(status))
                                .headers(h -> h.addAll(headers))
                                .body(BodyInserters.fromDataBuffers(Mono.just(Chunks.wrap(bytes))));
                    });
        }

        AtomicLong bytes = new AtomicLong();
        Flux<DataBuffer> body = stream.getResponseBody().flux()
                .doOnNext(b -> bytes.addAndGet(b.length))
                .map(Chunks::wrap)
                .doOnCancel(stream::cancel)
                .doFinally(sig -> {
                    boolean ok = sig.name().equals("ON_COMPLETE");
                    audit.info("{} caller={} route={} {} {} status={} bytes={} ms={}",
                            ok ? "OK" : "ABORT(" + sig + ")",
                            name(caller), route, method, path, status, bytes.get(), ms(startedAt));
                    auditBuffer.add(ok ? "OK" : "ABORT", name(caller), route, method, path, status, bytes.get(),
                            ms(startedAt), null, ok ? null : "response aborted (" + sig + ")");
                });

        return ServerResponse.status(HttpStatusCode.valueOf(status))
                .headers(h -> h.addAll(headers))
                .body(BodyInserters.fromDataBuffers(body));
    }

    private Mono<ServerResponse> failure(Throwable e, Caller caller, String route, String method, String path, long startedAt) {
        int status;
        String code;
        String message;
        if (e instanceof AgentErrorException ae) {
            status = ae.getStatus();
            code = status == 403 ? "forbidden_by_agent" : status == 504 ? "upstream_timeout" : "agent_error";
            message = ae.getMessage();
        } else if (e instanceof AgentUnavailableException) {
            status = 503;
            code = "agent_unavailable";
            message = e.getMessage();
        } else if (e instanceof TimeoutException) {
            status = 504;
            code = "agent_timeout";
            message = "no response from agent within " + props.getProxy().getResponseTimeout();
        } else if (e instanceof BodyTooLargeException) {
            status = 502;
            code = "rewrite_body_too_large";
            message = e.getMessage();
        } else {
            status = 502;
            code = "relay_error";
            message = e.toString();
        }
        audit.info("FAIL caller={} route={} {} {} status={} error={} ms={} message={}",
                name(caller), route, method, path, status, code, ms(startedAt), message);
        auditBuffer.add(status == 403 ? "DENY" : "FAIL", name(caller), route, method, path, status, null,
                ms(startedAt), code, message);
        return error(status, code, message);
    }

    static Mono<ServerResponse> error(int status, String code, String message) {
        return ServerResponse.status(HttpStatusCode.valueOf(status))
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Relay-Error", code)
                .bodyValue(Map.of("error", code, "message", message == null ? "" : message));
    }

    private static Mono<byte[]> aggregate(Flux<byte[]> chunks, long limit) {
        return chunks.collect(ByteArrayOutputStream::new, (out, b) -> {
            if (out.size() + (long) b.length > limit) {
                throw new BodyTooLargeException("response larger than rewrite limit " + limit + " bytes");
            }
            out.writeBytes(b);
        }).map(ByteArrayOutputStream::toByteArray);
    }

    /**
     * 把 Location 改写为代理地址；不属于该路由 base-url 的地址返回 null（保持原样）。
     * <ul>
     *   <li>绝对地址：以 base-url 开头，且后面紧跟 / ? # 或结束（避免 https://a.com 匹配 https://a.com.cn）</li>
     *   <li>以 / 开头的相对地址：在 base-url 的路径之下（base-url 无路径时全部算）</li>
     *   <li>不以 / 开头的相对地址（如 "page2"）不需要改写，客户端按当前代理地址解析即可</li>
     * </ul>
     */
    static String rewriteLocation(String location, String from, String proxyBase) {
        if (location == null || location.isEmpty()) {
            return null;
        }
        if (location.regionMatches(true, 0, from, 0, from.length())) {
            String rest = location.substring(from.length());
            return isBoundary(rest) ? proxyBase + rest : null;
        }
        if (location.startsWith("/") && !location.startsWith("//")) {
            String basePath = trimSlash(URI.create(from).getRawPath());
            if (basePath == null) {
                return proxyBase + location;
            }
            if (location.startsWith(basePath) && isBoundary(location.substring(basePath.length()))) {
                return proxyBase + location.substring(basePath.length());
            }
        }
        return null;
    }

    private static boolean isBoundary(String rest) {
        return rest.isEmpty() || rest.startsWith("/") || rest.startsWith("?") || rest.startsWith("#");
    }

    /** 把响应体里的上游绝对地址替换成代理地址（同时处理 JSON 中转义的 \/ 形式）。 */
    static byte[] rewriteUrls(byte[] body, String from, String to) {
        String s = new String(body, StandardCharsets.UTF_8);
        String rewritten = s.replace(from, to).replace(from.replace("/", "\\/"), to.replace("/", "\\/"));
        return rewritten.equals(s) ? body : rewritten.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean isJson(String contentType) {
        return contentType != null && contentType.toLowerCase().contains("json");
    }

    private static String trimSlash(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String name(Caller c) {
        return c == null ? "-" : c.getName();
    }

    private static long ms(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000;
    }

    static class BodyTooLargeException extends RuntimeException {
        BodyTooLargeException(String m) {
            super(m);
        }
    }
}
