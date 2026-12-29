package com.ainvr.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 事件独立成片存储：append-only JSONL + 内存索引 + 片段 MP4 文件。
 *
 * <p>与 {@link EventStore} 同构，不引入数据库。元数据位于
 * {@code <数据目录>/events/clips.jsonl}，文件位于
 * {@code <数据目录>/events/clips/<摄像头名称>/<yyyy-MM-dd>/<eventId>.mp4}
 * （配置独立成片目录时同理位于 {@code <成片目录>/<摄像头名称>/<yyyy-MM-dd>/<eventId>.mp4}）。
 * 状态机：QUEUED → GENERATING → READY / FAILED。</p>
 */
public class ClipStore {

    private static final Logger log = LoggerFactory.getLogger(ClipStore.class);

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_GENERATING = "GENERATING";
    public static final String STATUS_READY = "READY";
    public static final String STATUS_FAILED = "FAILED";

    private static final String LOG_FILE = "clips.jsonl";
    private static final String CLIPS_DIR = "clips";
    private static final String TMP_DIR = ".tmp";
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public record ClipRecord(long eventId, String did, String file, String status,
                             long startMs, long endMs, long durationMs, long size,
                             String error, long createdAt, long updatedAt) {
        public boolean ready() {
            return STATUS_READY.equals(status);
        }
    }

    private final Path eventsDir;
    private final Path clipsDir;
    private final Path logFile;
    /** 可选自定义成片目录（settings.clip.dir），为空时使用默认 clipsDir。 */
    private final java.util.function.Supplier<String> customDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final LinkedHashMap<Long, ClipRecord> clips = new LinkedHashMap<>();
    private long lineCount = 0;

    public ClipStore() {
        this(DataDir.get(), null);
    }

    public ClipStore(Path dataDir) {
        this(dataDir, null);
    }

    public ClipStore(Path dataDir, java.util.function.Supplier<String> customDir) {
        this.eventsDir = dataDir.resolve("events");
        this.clipsDir = eventsDir.resolve(CLIPS_DIR);
        this.customDir = customDir;
        this.logFile = eventsDir.resolve(LOG_FILE);
        load();
    }

    /** 配置的自定义成片目录；未配置/非法时返回 null。 */
    private Path customRoot() {
        if (customDir == null) {
            return null;
        }
        String s = customDir.get();
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            Path p = java.nio.file.Paths.get(s.trim());
            return p.isAbsolute() ? p.normalize() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 当前生效的成片根目录（自定义优先，否则默认 events/clips）。 */
    public Path activeRoot() {
        Path c = customRoot();
        return c != null ? c : clipsDir;
    }

    public synchronized Optional<ClipRecord> get(long eventId) {
        return Optional.ofNullable(clips.get(eventId));
    }

    public synchronized Map<Long, ClipRecord> snapshot() {
        return new LinkedHashMap<>(clips);
    }

    public synchronized ClipRecord put(ClipRecord rec) {
        clips.put(rec.eventId(), rec);
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("op", "put");
        line.put("clip", rec);
        append(line);
        return rec;
    }

    /** 删除片段元数据与文件（若存在）。 */
    public synchronized boolean remove(long eventId) {
        ClipRecord old = clips.remove(eventId);
        if (old == null) {
            return false;
        }
        deleteFile(old.file());
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("op", "delete");
        line.put("eventId", eventId);
        append(line);
        return true;
    }

    /** 仅删除片段文件（保留 FAILED/QUEUED 元数据），用于重新生成前清理旧文件。 */
    public synchronized void deleteFileOnly(long eventId) {
        ClipRecord old = clips.get(eventId);
        if (old != null) {
            deleteFile(old.file());
        }
    }

    public Path tempDir() {
        Path tmp = activeRoot().resolve(TMP_DIR);
        try {
            Files.createDirectories(tmp);
        } catch (IOException e) {
            log.debug("成片临时目录创建失败：{}", e.toString());
        }
        return tmp;
    }

    /**
     * 新片段路径：按「摄像头名称/日期」分目录，便于在文件管理中按摄像头与日期查找。
     * 未配置自定义目录时返回相对路径（历史默认目录下）；配置了自定义目录时返回该目录下的
     * 绝对路径，切换目录后旧片段仍可定位。
     */
    public String relPathFor(long eventId, String deviceName, String did, long epochMs) {
        LocalDateTime time = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault());
        String rel = DirNames.device(deviceName, did) + "/" + DirNames.date(time)
                + "/" + eventId + ".mp4";
        Path c = customRoot();
        return c != null ? c.resolve(rel).toString() : rel;
    }

    /** 相对/绝对路径 → 绝对路径；相对路径始终按默认目录解析（兼容旧记录），非法/越界返回 null。 */
    public Path filePath(String rel) {
        if (rel == null || rel.isBlank()) {
            return null;
        }
        try {
            Path raw = java.nio.file.Paths.get(rel);
            if (raw.isAbsolute()) {
                return raw.normalize();
            }
            Path p = clipsDir.resolve(rel).normalize();
            return p.startsWith(clipsDir) ? p : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 垃圾回收：删除事件已不存在的片段、READY 但文件丢失的记录，并按总容量上限
     * 从最旧片段开始淘汰。由后台定时任务周期调用。
     */
    public synchronized int collectGarbage(Collection<Long> aliveEventIds, long maxTotalBytes) {
        Set<Long> alive = Set.copyOf(aliveEventIds);
        List<ClipRecord> doomed = new ArrayList<>();
        long total = 0;
        for (ClipRecord c : clips.values()) {
            if (!alive.contains(c.eventId())) {
                doomed.add(c);
                continue;
            }
            Path p = filePath(c.file());
            if (STATUS_READY.equals(c.status())) {
                if (p == null || !Files.isRegularFile(p)) {
                    doomed.add(c);
                    continue;
                }
                total += Math.max(c.size(), fileSize(p));
            } else if (p != null && Files.isRegularFile(p)) {
                total += fileSize(p);
            }
        }
        for (ClipRecord c : doomed) {
            clips.remove(c.eventId());
            deleteFile(c.file());
        }
        if (maxTotalBytes > 0 && total > maxTotalBytes) {
            List<ClipRecord> byAge = new ArrayList<>(clips.values());
            byAge.sort(Comparator.comparingLong(ClipRecord::createdAt)
                    .thenComparingLong(ClipRecord::eventId));
            for (ClipRecord c : byAge) {
                if (total <= maxTotalBytes) {
                    break;
                }
                Path p = filePath(c.file());
                long fs = p == null ? 0 : fileSize(p);
                clips.remove(c.eventId());
                deleteFile(c.file());
                total -= Math.max(c.size(), fs);
                if (total < 0) {
                    total = 0;
                }
            }
        }
        if (!doomed.isEmpty() || total != totalSizeLocked()) {
            rewriteLog();
        }
        return doomed.size();
    }

    /** 当前片段元数据/文件总占用（估算，用于状态展示）。 */
    public synchronized long totalSize() {
        long total = 0;
        for (ClipRecord c : clips.values()) {
            Path p = filePath(c.file());
            long fs = p == null ? 0 : fileSize(p);
            total += Math.max(c.size(), fs);
        }
        return total;
    }

    private long totalSizeLocked() {
        long total = 0;
        for (ClipRecord c : clips.values()) {
            Path p = filePath(c.file());
            total += Math.max(c.size(), p == null ? 0 : fileSize(p));
        }
        return total;
    }

    private static long fileSize(Path p) {
        try {
            return Files.isRegularFile(p) ? Files.size(p) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    private void deleteFile(String rel) {
        Path p = filePath(rel);
        if (p == null) {
            return;
        }
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            log.debug("片段文件删除失败 {}：{}", rel, e.toString());
        }
    }

    private void load() {
        if (!Files.isRegularFile(logFile)) {
            return;
        }
        try (BufferedReader r = Files.newBufferedReader(logFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                lineCount++;
                if (line.isBlank()) {
                    continue;
                }
                try {
                    Map<String, Object> obj = mapper.readValue(line, MAP_TYPE);
                    String op = String.valueOf(obj.getOrDefault("op", ""));
                    long eventId = obj.get("eventId") instanceof Number n ? n.longValue() : 0L;
                    switch (op) {
                        case "put" -> {
                            ClipRecord rec = mapper.convertValue(obj.get("clip"), ClipRecord.class);
                            if (rec != null) {
                                clips.put(rec.eventId(), rec);
                            }
                        }
                        case "delete" -> clips.remove(eventId);
                        default -> log.debug("忽略未知片段日志操作：{}", op);
                    }
                } catch (Exception e) {
                    log.warn("片段日志跳过损坏行：{}", e.toString());
                }
            }
        } catch (IOException e) {
            log.warn("片段日志读取失败，按空启动：{}", e.toString());
        }
    }

    private void append(Map<String, Object> line) {
        try {
            Files.createDirectories(eventsDir);
            Files.writeString(logFile, mapper.writeValueAsString(line) + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            lineCount++;
            if (lineCount > (long) clips.size() * 3 + 200) {
                rewriteLog();
            }
        } catch (IOException e) {
            log.error("片段日志追加失败：{}", e.toString());
        }
    }

    private boolean rewriteLog() {
        Path tmp = logFile.resolveSibling(LOG_FILE + ".tmp");
        try {
            Files.createDirectories(eventsDir);
            try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                for (ClipRecord c : clips.values()) {
                    w.write(mapper.writeValueAsString(Map.of("op", "put", "clip", c)));
                    w.newLine();
                }
            }
            try {
                Files.move(tmp, logFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException unsupported) {
                Files.move(tmp, logFile, StandardCopyOption.REPLACE_EXISTING);
            }
            lineCount = clips.size();
            return true;
        } catch (Exception e) {
            log.warn("片段日志重写失败，保留原文件：{}", e.toString());
            return false;
        }
    }
}
