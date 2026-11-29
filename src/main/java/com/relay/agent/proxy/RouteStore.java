package com.relay.agent.proxy;

import com.relay.admin.AdminException;
import com.relay.admin.AdminPrincipal;
import com.relay.admin.ConfigYaml;
import com.relay.admin.ManagedFile;
import com.relay.admin.Text;
import com.relay.agent.AgentProperties;
import com.relay.agent.AgentProperties.Route;
import com.relay.protocol.RouteSummary;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.stereotype.Component;

import java.lang.reflect.RecordComponent;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * 白名单的唯一来源：启动时从 routes.yml（存在时）或 agent.yml 读取，控制台修改后校验、保存、原子替换（热加载）。
 * <p>
 * 原始配置（{@link RouteForm}，${ENV} 不展开）和编译后的规则（{@link RoutePolicy}，占位符已展开）分开保存：
 * 控制台和 routes.yml 里只出现占位符，注入头的真实值只在内存里。
 */
@Slf4j
@Component
@Profile("agent")
public class RouteStore {

    private static final Logger audit = LoggerFactory.getLogger("relay.audit");
    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{[^}]+}");
    private static final Pattern SENSITIVE = Pattern.compile("(?i).*(authorization|cookie|token|secret|key|password|credential).*");
    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    /** routes.yml 的格式。 */
    public record RoutesFile(Map<String, RouteForm> routes) {
    }

    /** 校验结果：errors 非空时不能保存；warnings 只是提醒。 */
    public record Validation(List<Text> errors, List<Text> warnings) {
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    private final ConfigurableEnvironment env;
    private final ManagedFile file;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private volatile Map<String, RouteForm> forms;
    private volatile Map<String, RoutePolicy> policies;

    public RouteStore(AgentProperties props, ConfigurableEnvironment env) {
        this.env = env;
        AgentProperties.Console c = props.getConsole();
        this.file = new ManagedFile(Path.of(c.getRoutesFile()), Path.of(c.getHistoryDir()), c.getHistoryKeep());
        Map<String, RouteForm> initial;
        if (file.exists()) {
            initial = parse(file.read().orElse(""), file.path().toString());
            if (!props.getRoutes().isEmpty()) {
                log.warn("{} exists, so relay.agent.routes in agent.yml is ignored", file.path());
            }
        } else {
            initial = rawFromAgentYml();
        }
        Map<String, RoutePolicy> compiled = new LinkedHashMap<>();
        List<Text> errors = compileAll(initial, compiled);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("invalid routes in " + source() + ": "
                    + String.join("; ", Text.in(errors, "en")));
        }
        this.forms = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(initial));
        this.policies = java.util.Collections.unmodifiableMap(compiled);
        policies.values().forEach(r -> log.info("route '{}' -> {}", r.getName(), r.getBaseUrl()));
        if (policies.isEmpty()) {
            log.warn("no proxy routes configured — all proxy requests will be rejected");
        }
        log.info("whitelist source: {}", source());
    }

    public String source() {
        return file.exists() ? file.path().toString() : "agent.yml (relay.agent.routes)";
    }

    public boolean managedByFile() {
        return file.exists();
    }

    public RoutePolicy policy(String name) {
        return name == null ? null : policies.get(name);
    }

    public Map<String, RoutePolicy> policies() {
        return policies;
    }

    public Map<String, RouteForm> forms() {
        return forms;
    }

    public void onChange(Runnable r) {
        listeners.add(r);
    }

    public List<RouteSummary> summaries() {
        List<RouteSummary> out = new ArrayList<>();
        forms.forEach((name, f) -> out.add(new RouteSummary(name, f.baseUrl(), f.allowMethods(), f.allowPaths(),
                f.denyPaths(), f.methodPaths(), f.stripHeaders(), List.copyOf(f.injectHeaders().keySet()),
                Boolean.TRUE.equals(f.rewriteLocation()), Boolean.TRUE.equals(f.rewriteBodyUrls()),
                f.responseTimeout(), f.maxRequestBody(), f.maxConcurrent())));
        return out;
    }

    // ---------------- 校验 / 预览 ----------------

    public Validation validate(String name, RouteForm form) {
        List<Text> errors = new ArrayList<>();
        List<Text> warnings = new ArrayList<>();
        validateOne(name, form.normalized(), errors, warnings);
        return new Validation(errors, warnings);
    }

    /** 用草稿编译一条规则（规则测试器、连通性测试用），不保存。 */
    public RoutePolicy compileDraft(String name, RouteForm form) {
        Validation v = validate(name, form);
        if (!v.ok()) {
            throw AdminException.badRequest(Text.of("The route has errors", "路由配置有错误"), v.errors());
        }
        return new RoutePolicy(name, form.normalized().toRoute(this::resolve));
    }

    /** 修改后完整的 routes.yml 内容（预览差异用）。 */
    public String render(Map<String, RouteForm> all) {
        return ConfigYaml.header("relay agent whitelist",
                "While this file exists, relay.agent.routes in agent.yml is ignored.")
                + ConfigYaml.YAML.writeValueAsString(new RoutesFile(all));
    }

    public String currentYaml() {
        return render(forms);
    }

    public Map<String, RouteForm> withPut(String name, RouteForm form) {
        Map<String, RouteForm> next = new LinkedHashMap<>(forms);
        next.put(name, form.normalized());
        return next;
    }

    public Map<String, RouteForm> withDelete(String name) {
        Map<String, RouteForm> next = new LinkedHashMap<>(forms);
        next.remove(name);
        return next;
    }

    // ---------------- 修改 ----------------

    public synchronized void put(AdminPrincipal who, String name, RouteForm form) {
        RouteForm old = forms.get(name);
        RouteForm now = form.normalized();
        if (now.equals(old)) {
            return;
        }
        Text summary = old == null
                ? Text.of("Added route " + name + " -> " + now.baseUrl(), "新增路由 " + name + " -> " + now.baseUrl())
                : Text.of("Updated route " + name + ": " + String.join(", ", changedFields(old, now)),
                "修改路由 " + name + "：" + String.join("、", changedFields(old, now)));
        save(withPut(name, now), who, old == null ? "create" : "update", summary);
    }

    public synchronized void delete(AdminPrincipal who, String name) {
        if (!forms.containsKey(name)) {
            throw routeNotFound(name);
        }
        save(withDelete(name), who, "delete", Text.of("Deleted route " + name, "删除路由 " + name));
    }

    public synchronized void restore(AdminPrincipal who, String versionId) {
        String content = file.readVersion(versionId).orElseThrow(() -> versionNotFound(versionId));
        save(parse(content, "version " + versionId), who, "restore",
                Text.of("Restored version " + versionId, "回滚到版本 " + versionId));
    }

    public List<ManagedFile.Version> versions() {
        return file.versions();
    }

    public String version(String id) {
        return file.readVersion(id).orElseThrow(() -> versionNotFound(id));
    }

    public List<ManagedFile.Change> changes(int limit) {
        return file.changes(limit);
    }

    public static AdminException routeNotFound(String name) {
        return AdminException.notFound(Text.of("Route '" + name + "' not found", "路由 '" + name + "' 不存在"));
    }

    private static AdminException versionNotFound(String id) {
        return AdminException.notFound(Text.of("Version " + id + " not found", "版本 " + id + " 不存在"));
    }

    private void save(Map<String, RouteForm> next, AdminPrincipal who, String action, Text summary) {
        Map<String, RoutePolicy> compiled = new LinkedHashMap<>();
        List<Text> errors = compileAll(next, compiled);
        if (!errors.isEmpty()) {
            throw AdminException.badRequest(Text.of("The whitelist has errors; nothing was saved",
                    "白名单配置有错误，未保存"), errors);
        }
        if (!file.exists()) {
            file.write(render(forms), who.name(), "import",
                    Text.of("Imported the existing whitelist from agent.yml", "从 agent.yml 导入现有白名单"));
        }
        ManagedFile.Version v = file.write(render(next), who.name(), action, summary);
        this.forms = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(next));
        this.policies = java.util.Collections.unmodifiableMap(compiled);
        audit.info("CONFIG user={} action={} file={} version={} summary={}", who.name(), action, file.path(), v.id(), summary.en());
        log.info("whitelist reloaded ({} route(s)): {}", compiled.size(), summary.en());
        listeners.forEach(r -> {
            try {
                r.run();
            } catch (RuntimeException e) {
                log.warn("route change listener failed: {}", e.toString());
            }
        });
    }

    private List<Text> compileAll(Map<String, RouteForm> all, Map<String, RoutePolicy> out) {
        List<Text> errors = new ArrayList<>();
        all.forEach((name, form) -> {
            List<Text> mine = new ArrayList<>();
            RouteForm f = form.normalized();
            validateOne(name, f, mine, new ArrayList<>());
            if (mine.isEmpty()) {
                try {
                    out.put(name, new RoutePolicy(name, f.toRoute(this::resolve)));
                } catch (RuntimeException e) {
                    mine.add(Text.raw(name + ": " + e.getMessage()));
                }
            }
            errors.addAll(mine);
        });
        return errors;
    }

    private void validateOne(String name, RouteForm f, List<Text> errors, List<Text> warnings) {
        String p = (name == null ? "?" : name) + ": ";
        if (name == null || !NAME.matcher(name).matches()) {
            errors.add(t(p, "route name may only contain letters, digits, _ and -, max 64 characters", "路由名只能包含字母、数字、_ 和 -，最长 64 个字符"));
        }
        if (f.baseUrl() == null || f.baseUrl().isBlank()) {
            errors.add(t(p, "base-url is required", "base-url 不能为空"));
        } else {
            try {
                URI u = URI.create(resolve(f.baseUrl()));
                if (!"http".equalsIgnoreCase(u.getScheme()) && !"https".equalsIgnoreCase(u.getScheme())) {
                    errors.add(t(p, "base-url must start with http:// or https://", "base-url 必须是 http:// 或 https://"));
                } else if (u.getHost() == null) {
                    errors.add(t(p, "base-url has no host name", "base-url 缺少主机名"));
                } else if (u.getRawQuery() != null || u.getRawFragment() != null) {
                    errors.add(t(p, "base-url must not contain a query string or #", "base-url 不能带查询串或 #"));
                } else if (u.getRawUserInfo() != null) {
                    errors.add(t(p, "base-url must not contain a user name or password; use inject-headers with an environment variable", "base-url 不能带用户名密码，凭证请用 inject-headers + 环境变量"));
                }
                if ("http".equalsIgnoreCase(u.getScheme())) {
                    warnings.add(t(p, "base-url uses plain http: credentials and data are not encrypted on the office network", "base-url 是明文 http，凭证和数据在办公网里不加密"));
                }
            } catch (IllegalArgumentException e) {
                errors.add(t(p, "base-url is invalid: " + e.getMessage(), "base-url 不合法：" + e.getMessage()));
            }
        }
        if (f.allowMethods().isEmpty()) {
            errors.add(t(p, "allow-methods needs at least one method", "allow-methods 至少要有一个方法"));
        }
        for (String m : f.allowMethods()) {
            if (!METHODS.contains(m)) {
                errors.add(t(p, "unsupported method " + m, "不支持的方法 " + m));
            }
        }
        for (String m : f.methodPaths().keySet()) {
            if (!f.allowMethods().contains(m)) {
                errors.add(t(p, "method-paths." + m + ": " + m + " must also be listed in allow-methods", "method-paths 里的 " + m + " 必须同时出现在 allow-methods 里"));
            }
            if (f.methodPaths().get(m).isEmpty()) {
                errors.add(t(p, "method-paths." + m + " needs at least one path (or remove " + m + " from allow-methods)", "method-paths." + m + " 至少要有一条路径（不想开放就从 allow-methods 去掉 " + m + "）"));
            }
        }
        for (String m : f.allowMethods()) {
            if (WRITE_METHODS.contains(m) && !f.methodPaths().containsKey(m)) {
                warnings.add(t(p, m + " is allowed on every path: for read-only use, limit it to specific endpoints with method-paths", m + " 对所有路径开放：只读场景建议用 method-paths 限定到具体接口"));
            }
        }
        try {
            Duration d = RouteForm.parseDuration(f.responseTimeout());
            if (d.isNegative() || d.isZero() || d.compareTo(Duration.ofHours(1)) > 0) {
                errors.add(t(p, "response-timeout must be between 1s and 1h", "response-timeout 要在 1s 到 1h 之间"));
            }
        } catch (RuntimeException e) {
            errors.add(t(p, "response-timeout is not a valid duration (e.g. 60s, 5m)", "response-timeout 格式不对（例如 60s、5m）"));
        }
        try {
            org.springframework.util.unit.DataSize.parse(f.maxRequestBody());
        } catch (RuntimeException e) {
            errors.add(t(p, "max-request-body is not a valid size (e.g. 1MB, 512KB)", "max-request-body 格式不对（例如 1MB、512KB）"));
        }
        if (f.maxConcurrent() == null || f.maxConcurrent() < 1 || f.maxConcurrent() > 1000) {
            errors.add(t(p, "max-concurrent must be between 1 and 1000", "max-concurrent 要在 1 到 1000 之间"));
        }
        for (String h : f.stripHeaders()) {
            if (!HEADER_NAME.matcher(h).matches()) {
                errors.add(t(p, "strip-headers: invalid header name '" + h + "'", "strip-headers 里的头名 '" + h + "' 不合法"));
            }
        }
        f.injectHeaders().forEach((h, v) -> {
            if (h == null || !HEADER_NAME.matcher(h).matches()) {
                errors.add(t(p, "inject-headers: invalid header name '" + h + "'", "inject-headers 里的头名 '" + h + "' 不合法"));
                return;
            }
            if (v == null) {
                errors.add(t(p, "inject-headers." + h + " has no value", "inject-headers." + h + " 没有值"));
                return;
            }
            if (SENSITIVE.matcher(h).matches() && !PLACEHOLDER.matcher(v).find()) {
                errors.add(t(p, "inject-headers." + h + " looks like a credential: write it as ${ENV_VAR_NAME} (set in agent.env), never as plain text", "inject-headers." + h + " 看起来是凭证，必须写成 ${环境变量名}（在 agent.env 里设置），不能直接写明文"));
                return;
            }
            try {
                env.resolveRequiredPlaceholders(v);
            } catch (IllegalArgumentException e) {
                errors.add(t(p, "inject-headers." + h + " refers to an environment variable that is not set: " + e.getMessage()
                        + " (add it to agent.env and restart the agent)", "inject-headers." + h + " 引用的环境变量没有设置：" + e.getMessage()
                        + "（在 agent.env 里加上后重启 agent）"));
            }
        });
        for (String pattern : concat(f.allowPaths(), f.denyPaths(), f.methodPaths())) {
            if (!pattern.startsWith("/")) {
                errors.add(t(p, "path pattern '" + pattern + "' must start with /", "路径规则 '" + pattern + "' 必须以 / 开头"));
            }
        }
    }

    private static Text t(String prefix, String en, String zh) {
        return Text.of(prefix + en, prefix + zh);
    }

    private static List<String> concat(List<String> a, List<String> b, Map<String, List<String>> c) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        c.values().forEach(out::addAll);
        return out;
    }

    private String resolve(String v) {
        return v == null ? null : env.resolveRequiredPlaceholders(v);
    }

    /** agent.yml 里的白名单，占位符保持原样（不能把展开后的凭证写进 routes.yml）。 */
    private Map<String, RouteForm> rawFromAgentYml() {
        Binder raw = new Binder(ConfigurationPropertySources.get(env));
        Map<String, Route> routes = raw.bind("relay.agent.routes", Bindable.mapOf(String.class, Route.class))
                .orElse(Map.of());
        Map<String, RouteForm> out = new LinkedHashMap<>();
        routes.forEach((k, v) -> out.put(k, RouteForm.from(v)));
        return out;
    }

    private static Map<String, RouteForm> parse(String yaml, String where) {
        try {
            RoutesFile f = ConfigYaml.YAML.readValue(yaml, RoutesFile.class);
            Map<String, RouteForm> out = new LinkedHashMap<>();
            if (f != null && f.routes() != null) {
                f.routes().forEach((k, v) -> out.put(k, v.normalized()));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("cannot parse " + where + ": " + e.getMessage(), e);
        }
    }

    private static List<String> changedFields(RouteForm a, RouteForm b) {
        List<String> out = new ArrayList<>();
        for (RecordComponent rc : RouteForm.class.getRecordComponents()) {
            try {
                if (!Objects.equals(rc.getAccessor().invoke(a), rc.getAccessor().invoke(b))) {
                    out.add(kebab(rc.getName()));
                }
            } catch (ReflectiveOperationException ignored) {
                // 不会发生
            }
        }
        return out.isEmpty() ? List.of("-") : out;
    }

    private static String kebab(String camel) {
        return camel.replaceAll("([a-z])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);
    }
}
