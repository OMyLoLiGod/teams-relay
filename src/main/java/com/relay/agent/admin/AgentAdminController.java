package com.relay.agent.admin;

import com.relay.admin.AdminException;
import com.relay.admin.AdminPrincipal;
import com.relay.admin.AuditBuffer;
import com.relay.admin.CertInfo;
import com.relay.admin.ManagedFile;
import com.relay.admin.Text;
import com.relay.agent.AgentLink;
import com.relay.agent.AgentProperties;
import com.relay.agent.proxy.ProxyExecutor;
import com.relay.agent.proxy.RouteForm;
import com.relay.agent.proxy.RoutePolicy;
import com.relay.agent.proxy.RouteStore;
import com.relay.agent.sink.MessageSink;
import com.relay.tls.TlsProperties;
import com.relay.tls.TlsSupport;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.lang.management.ManagementFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/** Mac 本机控制台的接口（/admin/api/**）。认证见 {@link ConsoleAuthFilter}。 */
@RestController
@Profile("agent")
@RequestMapping("/admin/api")
@RequiredArgsConstructor
public class AgentAdminController {

    private final AgentProperties props;
    private final AgentLink link;
    private final RouteStore routes;
    private final ProxyExecutor proxy;
    private final MessageSink sink;
    private final AuditBuffer auditBuffer;

    /** No authentication: lets the login page show the right instructions. */
    @GetMapping("/info")
    public Map<String, Object> info() {
        return Map.of("mode", "agent", "enabled", true);
    }

    @GetMapping("/me")
    public Map<String, Object> me(ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        return Map.of("mode", "agent", "name", who.name(), "role", who.role(), "version", version());
    }

    @GetMapping("/overview")
    public Mono<Map<String, Object>> overview() {
        return blocking(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            Map<String, Object> agent = new LinkedHashMap<>();
            agent.put("version", version());
            agent.put("startedAt", Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()));
            agent.put("java", System.getProperty("java.version"));
            agent.put("javaHome", System.getProperty("java.home"));
            agent.put("upstreamTrust", proxy.trustDescription());
            body.put("agent", agent);
            body.put("link", link.state());

            Map<String, Object> s = new LinkedHashMap<>();
            AgentProperties.Sink cfg = props.getSink();
            s.put("type", cfg.getType());
            switch (cfg.getType().toLowerCase()) {
                case "onedrive" -> {
                    s.put("outboxDir", cfg.getOnedrive().getOutboxDir());
                    s.put("tmpDir", cfg.getOnedrive().getTmpDir());
                    s.put("stuckAlert", com.relay.admin.Durations.format(cfg.getOnedrive().getStuckAlert()));
                }
                // webhook 地址里带签名，等同于密钥，只显示 target 名
                case "webhook" -> s.put("webhookTargets", List.copyOf(cfg.getWebhook().getTargets().keySet()));
                default -> { }
            }
            MessageSink.OutboxStatus st = sink.status();
            if (st != null) {
                s.put("stuckFiles", st.stuckFiles());
                s.put("oldestStuckSeconds", st.oldestStuckSeconds());
            }
            body.put("sink", s);

            AgentProperties.CertExpiry ce = props.getCertExpiry();
            body.put("certExpiry", Map.of(
                    "alertTarget", ce.getAlertTarget() == null ? "" : ce.getAlertTarget(),
                    "warnBefore", com.relay.admin.Durations.format(ce.getWarnBefore()),
                    "criticalBefore", com.relay.admin.Durations.format(ce.getCriticalBefore())));
            body.put("certificates", certificates());
            body.put("routes", routes.policies().size());
            body.put("routesSource", routes.source());
            return body;
        });
    }

    @GetMapping("/audit")
    public List<AuditBuffer.Event> audit(@RequestParam(required = false) String outcome,
                                         @RequestParam(required = false) String caller,
                                         @RequestParam(required = false) String route,
                                         @RequestParam(defaultValue = "300") int limit) {
        return auditBuffer.recent(Math.min(limit, 2000), e ->
                (blank(outcome) || outcome.equalsIgnoreCase(e.outcome()))
                        && (blank(caller) || caller.equals(e.caller()))
                        && (blank(route) || route.equals(e.route())));
    }

    // ---------------- 白名单 ----------------

    @GetMapping("/routes")
    public Map<String, Object> listRoutes() {
        List<Map<String, Object>> rows = new ArrayList<>();
        routes.forms().forEach((name, f) -> {
            RoutePolicy p = routes.policy(name);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("route", f);
            row.put("inflight", p == null ? 0 : p.inflight());
            rows.add(row);
        });
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", routes.source());
        body.put("managedByFile", routes.managedByFile());
        body.put("routes", rows);
        return body;
    }

    public record DraftRequest(String name, RouteForm route, Boolean delete) {
    }

    /** 按请求语言输出的校验结果。 */
    public record ValidationView(List<String> errors, List<String> warnings) {
        static ValidationView of(RouteStore.Validation v, String lang) {
            return new ValidationView(Text.in(v.errors(), lang), Text.in(v.warnings(), lang));
        }
    }

    @PostMapping("/routes/validate")
    public ValidationView validate(@RequestBody DraftRequest req, ServerWebExchange ex) {
        requireRoute(req.route());
        return ValidationView.of(routes.validate(req.name(), req.route()), Text.lang(ex.getRequest()));
    }

    /** 修改前后完整的 routes.yml，用来在页面上显示差异。 */
    @PostMapping("/routes/preview")
    public Map<String, Object> preview(@RequestBody DraftRequest req, ServerWebExchange ex) {
        String lang = Text.lang(ex.getRequest());
        String after;
        if (Boolean.TRUE.equals(req.delete())) {
            after = routes.render(routes.withDelete(req.name()));
        } else {
            requireRoute(req.route());
            after = routes.render(routes.withPut(req.name(), req.route()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("before", routes.currentYaml());
        body.put("after", after);
        body.put("validation", Boolean.TRUE.equals(req.delete()) ? new ValidationView(List.of(), List.of())
                : ValidationView.of(routes.validate(req.name(), req.route()), lang));
        return body;
    }

    @PutMapping("/routes/{name}")
    public Mono<Map<String, Object>> putRoute(@PathVariable String name, @RequestBody RouteForm form, ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        String lang = Text.lang(ex.getRequest());
        requireRoute(form);
        return blocking(() -> {
            RouteStore.Validation v = routes.validate(name, form);
            if (!v.ok()) {
                throw AdminException.badRequest(Text.of("The route has errors; nothing was saved",
                        "白名单配置有错误，未保存"), v.errors());
            }
            routes.put(who, name, form);
            return Map.of("ok", true, "warnings", Text.in(v.warnings(), lang));
        });
    }

    @DeleteMapping("/routes/{name}")
    public Mono<Map<String, Object>> deleteRoute(@PathVariable String name, ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        return blocking(() -> {
            routes.delete(who, name);
            return Map.of("ok", true);
        });
    }

    public record TestRequest(String name, RouteForm draft, String method, String path) {
    }

    /** 规则测试器：这个方法 + 路径会被放行还是拒绝，命中了哪条规则。draft 不为空时用草稿规则测试。 */
    @PostMapping("/routes/test")
    public Map<String, Object> test(@RequestBody TestRequest req) {
        RoutePolicy p = policyFor(req.name(), req.draft());
        String[] pq = splitQuery(req.path());
        RoutePolicy.Decision d = p.explain(req.method() == null ? "GET" : req.method().trim(), pq[0]);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", d);
        body.put("upstreamUrl", d.allowed() ? p.target(pq[0], pq[1]).toString() : null);
        return body;
    }

    /** 连通性测试：从 Mac 实际请求一次上游（只允许 GET / HEAD，不返回响应体）。 */
    @PostMapping("/routes/probe")
    public Mono<ProxyExecutor.ProbeResult> probe(@RequestBody TestRequest req) {
        RoutePolicy p = policyFor(req.name(), req.draft());
        String[] pq = splitQuery(req.path());
        return proxy.probe(p, req.method(), pq[0], pq[1]);
    }

    // ---------------- 历史版本 / 变更记录 ----------------

    @GetMapping("/config/current")
    public Mono<Map<String, Object>> currentConfig() {
        return blocking(() -> Map.of("file", routes.source(), "content", routes.currentYaml()));
    }

    @GetMapping("/config/versions")
    public Mono<List<ManagedFile.Version>> versions() {
        return blocking(routes::versions);
    }

    @GetMapping("/config/versions/{id}")
    public Mono<Map<String, Object>> version(@PathVariable String id) {
        return blocking(() -> Map.of("id", id, "content", routes.version(id)));
    }

    @PostMapping("/config/versions/{id}/restore")
    public Mono<Map<String, Object>> restore(@PathVariable String id, ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        return blocking(() -> {
            routes.restore(who, id);
            return Map.of("ok", true);
        });
    }

    @GetMapping("/config/changes")
    public Mono<List<ManagedFile.Change>> changes(@RequestParam(defaultValue = "200") int limit) {
        return blocking(() -> routes.changes(Math.min(limit, 2000)));
    }

    // ---------------- helpers ----------------

    private RoutePolicy policyFor(String name, RouteForm draft) {
        if (draft != null) {
            return routes.compileDraft(name == null || name.isBlank() ? "draft" : name, draft);
        }
        RoutePolicy p = routes.policy(name);
        if (p == null) {
            throw RouteStore.routeNotFound(name);
        }
        return p;
    }

    private static String[] splitQuery(String path) {
        if (path == null || path.isBlank()) {
            return new String[]{"/", null};
        }
        String p = path.trim();
        int q = p.indexOf('?');
        return q < 0 ? new String[]{p, null} : new String[]{p.substring(0, q), p.substring(q + 1)};
    }

    private static void requireRoute(RouteForm f) {
        if (f == null) {
            throw AdminException.badRequest(Text.of("Missing route configuration", "缺少路由配置"), null);
        }
    }

    private List<CertInfo> certificates() {
        List<CertInfo> out = new ArrayList<>();
        TlsProperties tls = props.getTls();
        try {
            for (X509Certificate c : TlsSupport.certificates(
                    TlsSupport.load(tls.getKeyStore(), tls.getKeyStorePassword(), tls.getKeyStoreType()))) {
                out.add(CertInfo.of(TlsSupport.isCa(c) ? "CA" : "agent", "agent.p12", c));
            }
            for (X509Certificate c : TlsSupport.certificates(
                    TlsSupport.load(tls.getTrustStore(), tls.getTrustStorePassword(), tls.getTrustStoreType()))) {
                out.add(CertInfo.of("CA", "truststore.p12", c));
            }
        } catch (RuntimeException ignored) {
            // keystore 读取失败不影响页面其他部分
        }
        for (X509Certificate c : link.lastServerChain()) {
            out.add(CertInfo.of(TlsSupport.isCa(c) ? "CA" : "server", "presented by server", c));
        }
        Map<String, CertInfo> unique = new LinkedHashMap<>();
        out.forEach(c -> unique.putIfAbsent(c.fingerprint(), c));
        List<CertInfo> list = new ArrayList<>(unique.values());
        list.sort(Comparator.comparing(CertInfo::notAfter));
        return list;
    }

    private static AdminPrincipal principal(ServerWebExchange ex) {
        AdminPrincipal p = ex.getAttribute(AdminPrincipal.ATTR);
        if (p == null) {
            throw new AdminException(401, "unauthorized", Text.raw("not authenticated"), null);
        }
        return p;
    }

    private static <T> Mono<T> blocking(Callable<T> c) {
        return Mono.fromCallable(c).subscribeOn(Schedulers.boundedElastic());
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String version() {
        String v = AgentAdminController.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }
}
