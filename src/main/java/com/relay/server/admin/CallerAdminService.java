package com.relay.server.admin;

import com.relay.admin.AdminException;
import com.relay.admin.AdminPrincipal;
import com.relay.admin.ConfigYaml;
import com.relay.admin.ManagedFile;
import com.relay.admin.Text;
import com.relay.server.CallerRegistry;
import com.relay.server.ServerProperties;
import com.relay.server.ServerProperties.Caller;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * 调用方管理：增删改、轮换令牌，保存到 callers.yml 并热加载。
 * <p>
 * callers.yml 不存在时，调用方来自 server.yml；第一次在页面上保存时，把当前调用方连同修改一起写进 callers.yml，
 * 之后以 callers.yml 为准。文件里只有令牌的 SHA-256，没有明文。
 */
@Slf4j
@Service
@Profile("server")
public class CallerAdminService {

    private static final Logger audit = LoggerFactory.getLogger("relay.audit");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** callers.yml 的格式。 */
    public record CallerFile(List<CallerDoc> callers) {
    }

    public record CallerDoc(String name, String description, String tokenSha256, List<String> routes, boolean messages) {
    }

    /** 新建或轮换后返回：令牌原文只在这里出现一次。 */
    public record IssuedToken(String name, String token, String tokenSha256) {
    }

    private final CallerRegistry registry;
    private final ManagedFile file;
    private final boolean ymlHasCallers;

    public CallerAdminService(ServerProperties props, CallerRegistry registry) {
        this.registry = registry;
        ServerProperties.Admin a = props.getAdmin();
        this.file = new ManagedFile(Path.of(a.getCallersFile()), Path.of(a.getHistoryDir()), a.getHistoryKeep());
        this.ymlHasCallers = !props.getCallers().isEmpty();
        if (file.exists()) {
            List<CallerDoc> docs = parse(file.read().orElse(""), file.path().toString());
            try {
                registry.replace(CallerRegistry.compile(toCallers(docs)), file.path().toString());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("invalid " + file.path() + ": " + e.getMessage(), e);
            }
            if (ymlHasCallers) {
                log.warn("{} exists, so relay.server.callers in server.yml is ignored", file.path());
            }
        }
    }

    public String source() {
        return file.exists() ? file.path().toString() : "server.yml (relay.server.callers)";
    }

    public boolean managedByFile() {
        return file.exists();
    }

    public List<CallerDoc> list() {
        return registry.entries().stream().map(CallerAdminService::doc).toList();
    }

    public synchronized IssuedToken create(AdminPrincipal who, CallerDoc req) {
        String token = newToken();
        String digest = HexFormat.of().formatHex(CallerRegistry.sha256(token));
        List<CallerDoc> docs = new ArrayList<>(list());
        if (docs.stream().anyMatch(d -> d.name().equals(req.name()))) {
            throw AdminException.conflict(Text.of("Caller '" + req.name() + "' already exists",
                    "调用方 '" + req.name() + "' 已存在"));
        }
        docs.add(new CallerDoc(req.name(), blankToNull(req.description()), digest, routes(req), req.messages()));
        save(docs, who, "create", Text.of(
                "Created caller " + req.name() + ", routes " + routes(req) + ", messages " + req.messages(),
                "新建调用方 " + req.name() + "，路由 " + routes(req) + "，发消息 " + req.messages()));
        return new IssuedToken(req.name(), token, digest);
    }

    public synchronized void update(AdminPrincipal who, String name, CallerDoc req) {
        CallerDoc old = find(name);
        CallerDoc now = new CallerDoc(name, blankToNull(req.description()), old.tokenSha256(), routes(req), req.messages());
        if (old.equals(now)) {
            return;
        }
        List<String> en = new ArrayList<>();
        List<String> zh = new ArrayList<>();
        if (!old.routes().equals(now.routes())) {
            en.add("routes " + old.routes() + " -> " + now.routes());
            zh.add("路由 " + old.routes() + " → " + now.routes());
        }
        if (old.messages() != now.messages()) {
            en.add("messages " + old.messages() + " -> " + now.messages());
            zh.add("发消息 " + old.messages() + " → " + now.messages());
        }
        if (!Objects.equals(old.description(), now.description())) {
            en.add("description changed");
            zh.add("说明已修改");
        }
        save(replace(name, d -> now), who, "update", Text.of("Updated caller " + name + ": " + String.join("; ", en),
                "修改调用方 " + name + "：" + String.join("；", zh)));
    }

    public synchronized IssuedToken rotate(AdminPrincipal who, String name) {
        find(name);
        String token = newToken();
        String digest = HexFormat.of().formatHex(CallerRegistry.sha256(token));
        save(replace(name, d -> new CallerDoc(d.name(), d.description(), digest, d.routes(), d.messages())),
                who, "rotate", Text.of("Rotated the token of " + name + " (the old token stopped working immediately)",
                        "轮换调用方 " + name + " 的令牌（旧令牌立即失效）"));
        return new IssuedToken(name, token, digest);
    }

    public synchronized void delete(AdminPrincipal who, String name) {
        find(name);
        List<CallerDoc> docs = new ArrayList<>(list());
        docs.removeIf(d -> d.name().equals(name));
        save(docs, who, "delete", Text.of("Deleted caller " + name + " (its token stopped working immediately)",
                "删除调用方 " + name + "（令牌立即失效）"));
    }

    public synchronized void restore(AdminPrincipal who, String versionId) {
        String content = file.readVersion(versionId).orElseThrow(() -> versionNotFound(versionId));
        List<CallerDoc> docs = parse(content, "version " + versionId);
        save(docs, who, "restore", Text.of("Restored version " + versionId, "回滚到版本 " + versionId));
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

    /** 当前生效的调用方，按 callers.yml 的格式输出（文件还不存在时就是第一次保存后会写入的内容）。 */
    public String currentYaml() {
        return render(list());
    }

    static AdminException versionNotFound(String id) {
        return AdminException.notFound(Text.of("Version " + id + " not found", "版本 " + id + " 不存在"));
    }

    private void save(List<CallerDoc> docs, AdminPrincipal who, String action, Text summary) {
        List<CallerRegistry.Entry> compiled;
        try {
            compiled = CallerRegistry.compile(toCallers(docs));
        } catch (IllegalArgumentException e) {
            throw AdminException.badRequest(Text.raw(e.getMessage()), List.of(Text.raw(e.getMessage())));
        }
        if (!file.exists()) {
            // 第一次保存：先把 server.yml 里的现状存一个版本，便于回滚到"页面接管之前"
            file.write(render(list()), who.name(), "import",
                    Text.of("Imported existing callers from server.yml", "从 server.yml 导入现有调用方"));
        }
        ManagedFile.Version v = file.write(render(docs), who.name(), action, summary);
        registry.replace(compiled, file.path().toString());
        audit.info("CONFIG user={} action={} file={} version={} summary={}", who.name(), action, file.path(), v.id(), summary.en());
    }

    private String render(List<CallerDoc> docs) {
        return ConfigYaml.header("relay callers (only the SHA-256 of each token is stored)",
                "While this file exists, relay.server.callers in server.yml is ignored.")
                + ConfigYaml.YAML.writeValueAsString(new CallerFile(docs));
    }

    private static List<CallerDoc> parse(String yaml, String where) {
        try {
            CallerFile f = ConfigYaml.YAML.readValue(yaml, CallerFile.class);
            return f == null || f.callers() == null ? List.of() : f.callers();
        } catch (Exception e) {
            throw new IllegalStateException("cannot parse " + where + ": " + e.getMessage(), e);
        }
    }

    private List<CallerDoc> replace(String name, UnaryOperator<CallerDoc> fn) {
        return list().stream().map(d -> d.name().equals(name) ? fn.apply(d) : d).toList();
    }

    private CallerDoc find(String name) {
        return list().stream().filter(d -> d.name().equals(name)).findFirst()
                .orElseThrow(() -> AdminException.notFound(Text.of("Caller '" + name + "' not found",
                        "调用方 '" + name + "' 不存在")));
    }

    private static CallerDoc doc(CallerRegistry.Entry e) {
        Caller c = e.caller();
        return new CallerDoc(c.getName(), c.getDescription(), e.digestHex(), List.copyOf(c.getRoutes()), c.isMessages());
    }

    private static List<Caller> toCallers(List<CallerDoc> docs) {
        List<Caller> out = new ArrayList<>();
        for (CallerDoc d : docs) {
            Caller c = new Caller();
            c.setName(d.name());
            c.setDescription(d.description());
            c.setTokenSha256(d.tokenSha256());
            c.setRoutes(new ArrayList<>(d.routes() == null ? List.of() : d.routes()));
            c.setMessages(d.messages());
            out.add(c);
        }
        return out;
    }

    private static List<String> routes(CallerDoc req) {
        return req.routes() == null ? List.of() : req.routes().stream().map(String::trim).filter(s -> !s.isEmpty())
                .distinct().toList();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String newToken() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
