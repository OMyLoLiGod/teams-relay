package com.relay.admin;

import com.relay.protocol.FrameCodec;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 由管理页面维护的配置文件（callers.yml / routes.yml）：
 * <ul>
 *   <li>原子写入（同目录临时文件 + rename），POSIX 上权限 600；</li>
 *   <li>每次保存都在 history 目录留一份完整副本（保留最近 N 份），可以回滚；</li>
 *   <li>每次变更追加一行到 changes.jsonl：时间、操作人、动作、摘要。</li>
 * </ul>
 */
@Slf4j
public class ManagedFile {

    private static final DateTimeFormatter ID = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);
    private static final Pattern VERSION_ID = Pattern.compile("\\d{8}-\\d{6}-\\d{3}(-\\d+)?");

    /** 一个历史版本（内容就是那次保存后的完整文件）。 */
    public record Version(String id, Instant savedAt, String user, String action, String summary, String summaryZh,
                          long size) {
    }

    /** 一条变更记录。 */
    public record Change(Instant at, String user, String action, String summary, String summaryZh, String version) {
    }

    private final Path file;
    private final Path historyDir;
    private final int keep;

    public ManagedFile(Path file, Path historyRoot, int keep) {
        this.file = file.toAbsolutePath().normalize();
        String base = this.file.getFileName().toString().replaceFirst("\\.[^.]+$", "");
        this.historyDir = historyRoot.toAbsolutePath().normalize().resolve(base);
        this.keep = Math.max(1, keep);
    }

    public Path path() {
        return file;
    }

    public boolean exists() {
        return Files.isRegularFile(file);
    }

    public synchronized Optional<String> read() {
        if (!exists()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
    }

    /** 写入新内容，同时保存历史版本、记录变更。 */
    public synchronized Version write(String content, String user, String action, Text summary) {
        try {
            Files.createDirectories(file.getParent());
            Files.createDirectories(historyDir);
            restrict(historyDir, true);

            Path tmp = file.resolveSibling("." + file.getFileName() + ".tmp");
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            restrict(tmp, false);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }

            Instant now = Instant.now();
            String id = uniqueId(now);
            Path copy = historyDir.resolve(id + ".yml");
            Files.writeString(copy, content, StandardCharsets.UTF_8);
            restrict(copy, false);
            Version v = new Version(id, now, user, action, summary.en(), summary.zh(),
                    content.getBytes(StandardCharsets.UTF_8).length);
            Path meta = historyDir.resolve(id + ".meta.json");
            Files.writeString(meta, FrameCodec.JSON.writeValueAsString(v), StandardCharsets.UTF_8);
            restrict(meta, false);

            Path log = historyDir.resolve("changes.jsonl");
            Files.writeString(log, FrameCodec.JSON.writeValueAsString(new Change(now, user, action, summary.en(), summary.zh(), id)) + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            restrict(log, false);

            prune();
            return v;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + file, e);
        }
    }

    /** 历史版本，最新的在前。 */
    public synchronized List<Version> versions() {
        if (!Files.isDirectory(historyDir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(historyDir)) {
            List<Version> out = new ArrayList<>();
            for (Path p : s.filter(p -> p.getFileName().toString().endsWith(".meta.json")).toList()) {
                try {
                    out.add(FrameCodec.JSON.readValue(Files.readString(p, StandardCharsets.UTF_8), Version.class));
                } catch (Exception e) {
                    log.warn("ignoring unreadable history entry {}: {}", p, e.toString());
                }
            }
            out.sort(Comparator.comparing(Version::id).reversed());
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + historyDir, e);
        }
    }

    public synchronized Optional<String> readVersion(String id) {
        if (id == null || !VERSION_ID.matcher(id).matches()) {
            return Optional.empty();
        }
        Path p = historyDir.resolve(id + ".yml");
        if (!Files.isRegularFile(p)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(p, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + p, e);
        }
    }

    /** 变更记录，最新的在前。 */
    public synchronized List<Change> changes(int limit) {
        Path log = historyDir.resolve("changes.jsonl");
        if (!Files.isRegularFile(log)) {
            return List.of();
        }
        try {
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
            List<Change> out = new ArrayList<>();
            for (int i = lines.size() - 1; i >= 0 && out.size() < limit; i--) {
                String line = lines.get(i).trim();
                if (!line.isEmpty()) {
                    try {
                        out.add(FrameCodec.JSON.readValue(line, Change.class));
                    } catch (Exception ignored) {
                        // 跳过损坏的行
                    }
                }
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + log, e);
        }
    }

    private String uniqueId(Instant now) {
        String base = ID.format(now);
        String id = base;
        for (int i = 1; Files.exists(historyDir.resolve(id + ".yml")); i++) {
            id = base + "-" + i;
        }
        return id;
    }

    private void prune() throws IOException {
        List<Version> all = versions();
        for (Version v : all.subList(Math.min(keep, all.size()), all.size())) {
            Files.deleteIfExists(historyDir.resolve(v.id() + ".yml"));
            Files.deleteIfExists(historyDir.resolve(v.id() + ".meta.json"));
        }
    }

    private static void restrict(Path p, boolean dir) {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            try {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(dir ? "rwx------" : "rw-------"));
            } catch (IOException | UnsupportedOperationException ignored) {
                // 尽力而为
            }
        }
    }
}
