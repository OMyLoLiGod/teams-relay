package com.relay.agent.sink;

import com.relay.agent.AgentProperties;
import com.relay.protocol.FrameCodec;
import com.relay.protocol.RelayMessage;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;

/**
 * 每条消息写成 outbox 目录下的一个 JSON 文件，由 OneDrive 客户端同步，Power Automate 读取后发到 Teams 并删除文件。
 * <ul>
 *   <li>先在 OneDrive 之外的 tmp-dir 写完整文件，再原子移动进 outbox：云端只会看到"新建了一个完整的 .json"；</li>
 *   <li>文件名 {epochMillis}_{id}.json，唯一且可排序；</li>
 *   <li>Flow 处理完会删除文件，所以 outbox 里长时间不消失的 .json = 同步或 Flow 出了问题。</li>
 * </ul>
 */
@Slf4j
public class OneDriveSink implements MessageSink {

    private final Path outbox;
    private final Path tmpDir;
    private final Duration stuckAlert;
    private volatile boolean atomicMoveWarned;
    private volatile OutboxStatus lastStatus = new OutboxStatus(0, 0);

    public OneDriveSink(AgentProperties.OneDrive cfg) {
        if (cfg.getOutboxDir() == null || cfg.getOutboxDir().isBlank()) {
            throw new IllegalStateException("relay.agent.sink.onedrive.outbox-dir is required for sink type 'onedrive'");
        }
        this.outbox = Path.of(cfg.getOutboxDir()).toAbsolutePath().normalize();
        this.tmpDir = Path.of(cfg.getTmpDir()).toAbsolutePath().normalize();
        this.stuckAlert = cfg.getStuckAlert();
        if (tmpDir.startsWith(outbox)) {
            throw new IllegalStateException("relay.agent.sink.onedrive.tmp-dir must not be inside outbox-dir");
        }
        try {
            Files.createDirectories(outbox);
            Files.createDirectories(tmpDir);
        } catch (IOException e) {
            throw new IllegalStateException("cannot create outbox/tmp dir: " + e.getMessage(), e);
        }
        if (!Files.isWritable(outbox) || !Files.isWritable(tmpDir)) {
            throw new IllegalStateException("outbox dir or tmp dir is not writable: " + outbox + ", " + tmpDir);
        }
        log.info("OneDrive outbox: {} (tmp: {})", outbox, tmpDir);
    }

    @Override
    public Mono<Void> deliver(RelayMessage m) {
        return Mono.fromCallable(() -> write(m)).subscribeOn(Schedulers.boundedElastic()).then();
    }

    private Path write(RelayMessage m) throws IOException {
        long ts = m.createdAt() == null ? System.currentTimeMillis() : m.createdAt().toEpochMilli();
        String base = ts + "_" + m.id().replaceAll("[^A-Za-z0-9-]", "");
        Path tmp = tmpDir.resolve(base + ".json");
        Path target = outbox.resolve(base + ".json");
        Files.write(tmp, FrameCodec.JSON.writeValueAsBytes(m));
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            // tmp-dir 和 outbox 不在同一个卷上：退化为复制+删除（OneDrive 一般会等文件写完再上传）
            if (!atomicMoveWarned) {
                atomicMoveWarned = true;
                log.warn("atomic move from {} to {} not supported; put tmp-dir on the same volume as the outbox", tmpDir, outbox);
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        log.info("wrote message id={} target={} -> {}", m.id(), m.target(), target.getFileName());
        return target;
    }

    @Override
    public OutboxStatus status() {
        int stuck = 0;
        long oldest = 0;
        Instant now = Instant.now();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(outbox, "*.json")) {
            for (Path f : files) {
                long age = Duration.between(Files.getLastModifiedTime(f).toInstant(), now).toSeconds();
                if (age >= stuckAlert.toSeconds()) {
                    stuck++;
                    oldest = Math.max(oldest, age);
                }
            }
        } catch (IOException e) {
            log.warn("cannot scan outbox {}: {}", outbox, e.toString());
        }
        if (stuck > 0) {
            log.warn("{} file(s) in outbox older than {} (oldest {}s): OneDrive not syncing or Power Automate flow not running?",
                    stuck, stuckAlert, oldest);
        } else if (lastStatus.stuckFiles() > 0) {
            log.info("outbox is healthy again");
        }
        lastStatus = new OutboxStatus(stuck, oldest);
        return lastStatus;
    }
}
