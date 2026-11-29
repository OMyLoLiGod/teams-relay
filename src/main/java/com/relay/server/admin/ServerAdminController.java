package com.relay.server.admin;

import com.relay.admin.AdminException;
import com.relay.admin.AdminPrincipal;
import com.relay.admin.AuditBuffer;
import com.relay.admin.CertInfo;
import com.relay.admin.ManagedFile;
import com.relay.admin.Text;
import com.relay.protocol.FrameCodec;
import com.relay.protocol.FrameHeader;
import com.relay.protocol.RelayMessage;
import com.relay.protocol.RouteSummary;
import com.relay.server.ServerProperties;
import com.relay.server.agent.AgentHub;
import com.relay.server.agent.AgentSession;
import com.relay.server.message.MessageStore;
import com.relay.server.message.StoredMessage;
import com.relay.tls.TlsProperties;
import com.relay.tls.TlsSupport;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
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
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;

/** server 端管理接口（/admin/api/**）。认证见 {@link AdminAuthFilter}。 */
@RestController
@Profile("server")
@RequestMapping("/admin/api")
@RequiredArgsConstructor
public class ServerAdminController {

    private final ServerProperties props;
    private final AgentHub hub;
    private final MessageStore store;
    private final AuditBuffer auditBuffer;
    private final CallerAdminService callers;
    private final AdminAuthFilter adminAuth;

    @Value("${server.address:127.0.0.1}")
    private String httpAddress;
    @Value("${server.port:8080}")
    private int httpPort;

    /** No authentication: lets the login page show the right instructions. */
    @GetMapping("/info")
    public Map<String, Object> info() {
        return Map.of("mode", "server", "enabled", adminAuth.enabled());
    }

    @GetMapping("/me")
    public Map<String, Object> me(ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        return Map.of("mode", "server", "name", who.name(), "role", who.role(), "version", version());
    }

    @GetMapping("/overview")
    public Mono<Map<String, Object>> overview() {
        return blocking(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            Map<String, Object> server = new LinkedHashMap<>();
            server.put("version", version());
            server.put("startedAt", Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()));
            server.put("httpListen", httpAddress + ":" + httpPort);
            ServerProperties.AgentListener al = props.getAgentListener();
            server.put("agentListen", al.getHost() + ":" + al.getPort() + al.getPath());
            server.put("allowedAgentCn", al.getAllowedCn());
            server.put("java", System.getProperty("java.version"));
            body.put("server", server);

            Map<String, Object> agent = new LinkedHashMap<>();
            AgentSession s = hub.active().orElse(null);
            agent.put("connected", s != null);
            if (s != null) {
                agent.put("commonName", s.getCommonName());
                agent.put("remoteAddress", s.getRemoteAddress());
                agent.put("version", s.getAgentVersion());
                agent.put("connectedAt", s.getConnectedAt());
                agent.put("activeProxyStreams", s.activeStreams());
            }
            agent.put("lastDisconnectAt", hub.getLastDisconnectAt());
            agent.put("lastDisconnectReason", hub.getLastDisconnectReason());
            body.put("agent", agent);

            FrameHeader st = hub.getLastAgentStatus();
            if (st != null) {
                body.put("outbox", Map.of("stuckFiles", st.getStuckFiles(),
                        "oldestStuckSeconds", st.getOldestStuckSeconds() == null ? 0 : st.getOldestStuckSeconds(),
                        "reportedAt", hub.getLastAgentStatusAt()));
            }

            ServerProperties.Messages mc = props.getMessages();
            Map<String, Object> messages = new LinkedHashMap<>();
            messages.put("counts", store.countsByStatus());
            messages.put("maxQueued", mc.getMaxQueued());
            messages.put("ttl", com.relay.admin.Durations.format(mc.getTtl()));
            messages.put("retention", com.relay.admin.Durations.format(mc.getRetention()));
            body.put("messages", messages);

            body.put("certificates", certificates(s));
            body.put("callers", callers.list().size());
            body.put("callersSource", callers.source());
            body.put("routesReported", hub.getAgentRoutes() == null ? null : hub.getAgentRoutes().size());
            return body;
        });
    }

    @GetMapping("/messages")
    public List<Map<String, Object>> messages(@RequestParam(required = false) String status,
                                              @RequestParam(required = false) String caller,
                                              @RequestParam(required = false) String q,
                                              @RequestParam(defaultValue = "200") int limit) {
        String needle = q == null ? null : q.toLowerCase(Locale.ROOT);
        List<StoredMessage> all = store.snapshot();
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0 && out.size() < Math.min(limit, 1000); i--) {
            StoredMessage m = all.get(i);
            if (status != null && !status.isBlank() && !m.status().name().equalsIgnoreCase(status)) {
                continue;
            }
            if (caller != null && !caller.isBlank() && !caller.equals(m.caller())) {
                continue;
            }
            RelayMessage msg = parse(m.payload());
            if (needle != null && !needle.isBlank() && !(contains(msg == null ? null : msg.title(), needle)
                    || contains(msg == null ? null : msg.text(), needle) || contains(m.target(), needle) || m.id().contains(needle))) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", m.id());
            row.put("caller", m.caller());
            row.put("target", m.target());
            row.put("title", msg == null ? null : msg.title());
            row.put("text", msg == null ? null : clip(msg.text(), 2000));
            row.put("level", msg == null ? null : msg.level());
            row.put("status", m.status().name());
            row.put("attempts", m.attempts());
            row.put("createdAt", Instant.ofEpochMilli(m.createdAt()));
            row.put("deliveredAt", m.deliveredAt() == null ? null : Instant.ofEpochMilli(m.deliveredAt()));
            row.put("lastError", m.lastError());
            row.put("idempotencyKey", m.idempotencyKey());
            out.add(row);
        }
        return out;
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

    /** Mac 当前的白名单（agent 上报，只读）+ 每条路由有哪些调用方可以用。 */
    @GetMapping("/routes")
    public Map<String, Object> routes() {
        List<RouteSummary> reported = hub.getAgentRoutes();
        List<CallerAdminService.CallerDoc> cs = callers.list();
        List<Map<String, Object>> rows = new ArrayList<>();
        if (reported != null) {
            for (RouteSummary r : reported) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("route", r);
                row.put("callers", cs.stream()
                        .filter(c -> c.routes().contains("*") || c.routes().contains(r.name()))
                        .map(CallerAdminService.CallerDoc::name).toList());
                rows.add(row);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reported", reported != null);
        body.put("reportedAt", hub.getAgentRoutesAt());
        body.put("source", hub.getAgentRoutesSource());
        body.put("agentConnected", hub.active().isPresent());
        body.put("routes", rows);
        return body;
    }

    // ---------------- 调用方 ----------------

    @GetMapping("/callers")
    public Map<String, Object> listCallers() {
        List<String> known = hub.getAgentRoutes() == null ? null
                : hub.getAgentRoutes().stream().map(RouteSummary::name).toList();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (CallerAdminService.CallerDoc c : callers.list()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", c.name());
            row.put("description", c.description());
            row.put("routes", c.routes());
            row.put("messages", c.messages());
            row.put("tokenFingerprint", c.tokenSha256().substring(0, 12));
            row.put("unknownRoutes", known == null ? List.of()
                    : c.routes().stream().filter(r -> !r.equals("*") && !known.contains(r)).toList());
            rows.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", callers.source());
        body.put("managedByFile", callers.managedByFile());
        body.put("knownRoutes", known);
        body.put("callers", rows);
        return body;
    }

    public record CallerRequest(String name, String description, List<String> routes, Boolean messages) {
        CallerAdminService.CallerDoc doc(String forcedName) {
            return new CallerAdminService.CallerDoc(forcedName != null ? forcedName : name, description, null,
                    routes, messages == null || messages);
        }
    }

    @PostMapping("/callers")
    public Mono<CallerAdminService.IssuedToken> createCaller(@RequestBody CallerRequest req, ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        return blocking(() -> callers.create(who, req.doc(null)));
    }

    @PutMapping("/callers/{name}")
    public Mono<Map<String, Object>> updateCaller(@PathVariable String name, @RequestBody CallerRequest req,
                                                  ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        return blocking(() -> {
            callers.update(who, name, req.doc(name));
            return Map.of("ok", true);
        });
    }

    @PostMapping("/callers/{name}/rotate")
    public Mono<CallerAdminService.IssuedToken> rotateCaller(@PathVariable String name, ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        return blocking(() -> callers.rotate(who, name));
    }

    @DeleteMapping("/callers/{name}")
    public Mono<Map<String, Object>> deleteCaller(@PathVariable String name, ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        return blocking(() -> {
            callers.delete(who, name);
            return Map.of("ok", true);
        });
    }

    // ---------------- 历史版本 / 变更记录 ----------------

    @GetMapping("/config/current")
    public Mono<Map<String, Object>> currentConfig() {
        return blocking(() -> Map.of("file", callers.source(), "content", callers.currentYaml()));
    }

    @GetMapping("/config/versions")
    public Mono<List<ManagedFile.Version>> versions() {
        return blocking(callers::versions);
    }

    @GetMapping("/config/versions/{id}")
    public Mono<Map<String, Object>> version(@PathVariable String id) {
        return blocking(() -> Map.of("id", id, "content", callers.version(id)));
    }

    @PostMapping("/config/versions/{id}/restore")
    public Mono<Map<String, Object>> restore(@PathVariable String id, ServerWebExchange ex) {
        AdminPrincipal who = principal(ex);
        return blocking(() -> {
            callers.restore(who, id);
            return Map.of("ok", true);
        });
    }

    @GetMapping("/config/changes")
    public Mono<List<ManagedFile.Change>> changes(@RequestParam(defaultValue = "200") int limit) {
        return blocking(() -> callers.changes(Math.min(limit, 2000)));
    }

    // ---------------- helpers ----------------

    private List<CertInfo> certificates(AgentSession s) {
        List<CertInfo> out = new ArrayList<>();
        TlsProperties tls = props.getAgentListener().getTls();
        try {
            for (X509Certificate c : TlsSupport.certificates(
                    TlsSupport.load(tls.getKeyStore(), tls.getKeyStorePassword(), tls.getKeyStoreType()))) {
                out.add(CertInfo.of(TlsSupport.isCa(c) ? "CA" : "server", "server.p12", c));
            }
            for (X509Certificate c : TlsSupport.certificates(
                    TlsSupport.load(tls.getTrustStore(), tls.getTrustStorePassword(), tls.getTrustStoreType()))) {
                out.add(CertInfo.of("CA", "truststore.p12", c));
            }
        } catch (RuntimeException e) {
            // keystore 读取失败不影响页面其他部分
        }
        if (s != null && !s.getPeerChain().isEmpty()) {
            out.add(CertInfo.of("agent", "presented by agent", s.getPeerChain().getFirst()));
        }
        // 同一张证书（例如 CA）可能出现在多处，只保留一条
        Map<String, CertInfo> unique = new LinkedHashMap<>();
        out.forEach(c -> unique.putIfAbsent(c.fingerprint(), c));
        List<CertInfo> list = new ArrayList<>(unique.values());
        list.sort(Comparator.comparing(CertInfo::notAfter));
        return list;
    }

    static AdminPrincipal principal(ServerWebExchange ex) {
        AdminPrincipal p = ex.getAttribute(AdminPrincipal.ATTR);
        if (p == null) {
            throw new AdminException(401, "unauthorized", Text.raw("not authenticated"), null);
        }
        return p;
    }

    static <T> Mono<T> blocking(Callable<T> c) {
        return Mono.fromCallable(c).subscribeOn(Schedulers.boundedElastic());
    }

    private static RelayMessage parse(String payload) {
        try {
            return FrameCodec.JSON.readValue(payload, RelayMessage.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean contains(String s, String needle) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String clip(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max) + "…";
    }

    static String version() {
        String v = ServerAdminController.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }
}
