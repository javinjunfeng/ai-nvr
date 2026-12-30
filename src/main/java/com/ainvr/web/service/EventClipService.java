package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.ClipSettings;
import com.ainvr.store.ClipStore;
import com.ainvr.store.ClipStore.ClipRecord;
import com.ainvr.store.EventStore;
import com.ainvr.store.EventStore.AlarmEvent;
import com.ainvr.web.api.ApiException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 事件独立成片服务（v2.4.0）：把事件前后若干秒的录像合并成单个 MP4 并缓存。
 *
 * <p>自动成片监听 {@link EventStore} 的新增/合并/精化事件；按需成片由接口触发。
 * 生成复用 {@link VideoExportService} 的流拷贝合并（不重编码）；若事件仍在运动录像尾段内，
 * 任务会等待分段覆盖到目标结束时间（最多到 目标结束 + 尾延时 + 60s），超时或完全没有录像
 * 则标记 FAILED 并保留原因。单个后台线程串行生成，避免多路合并任务压垮 NAS 磁盘/CPU。</p>
 */
@Service
public class EventClipService {

    private static final Logger log = LoggerFactory.getLogger(EventClipService.class);

    /** 支持自动成片的事件类型（offline/reconnect/alarm 无画面，不生成）。 */
    private static final Set<String> CLIP_TYPES = Set.of("motion", "person", "vehicle", "pet", "other");
    private static final Set<String> PRESENCE_TYPES = Set.of("stationary", "loitering");

    private final EventStore events;
    private final ClipStore clips;
    private final RecordingService recordings;
    private final VideoExportService exportService;
    private final AppSettingsStore settingsStore;
    private final Clock clock;
    /** 已排队/正在生成的 eventId（防止同一事件重复入队）。 */
    private final Set<Long> pending = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService worker =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "event-clip-worker");
                t.setDaemon(true);
                return t;
            });

    @Autowired
    public EventClipService(EventStore events, ClipStore clips, RecordingService recordings,
                            VideoExportService exportService, AppSettingsStore settingsStore) {
        this(events, clips, recordings, exportService, settingsStore, Clock.systemUTC());
    }

    /** 测试可注入可控时钟。 */
    EventClipService(EventStore events, ClipStore clips, RecordingService recordings,
                     VideoExportService exportService, AppSettingsStore settingsStore, Clock clock) {
        this.events = events;
        this.clips = clips;
        this.recordings = recordings;
        this.exportService = exportService;
        this.settingsStore = settingsStore;
        this.clock = clock;
    }

    @PostConstruct
    public void start() {
        events.addChangeListener(this::onEventChanged);
        events.addDeleteListener(this::onEventDeleted);
        worker.scheduleWithFixedDelay(this::gcSafe, 60, 600, TimeUnit.SECONDS);
        // 服务重启会丢失内存中的生成队列：把 QUEUED/GENERATING 的片段重新入队，
        // 避免事件列表永久停在「片段生成中」。
        worker.execute(this::resumePendingSafe);
    }

    private void resumePendingSafe() {
        try {
            int resumed = 0;
            for (ClipRecord rec : clips.snapshot().values()) {
                if (!ClipStore.STATUS_QUEUED.equals(rec.status())
                        && !ClipStore.STATUS_GENERATING.equals(rec.status())) {
                    continue;
                }
                if (events.find(rec.eventId()).isEmpty()) {
                    clips.remove(rec.eventId());
                    continue;
                }
                if (rec.startMs() <= 0 || rec.endMs() <= rec.startMs()) {
                    continue;
                }
                if (pending.add(rec.eventId())) {
                    worker.execute(() -> runJob(rec.eventId()));
                    resumed++;
                }
            }
            if (resumed > 0) {
                log.info("事件成片恢复入队 {} 条（服务重启后续跑）", resumed);
            }
        } catch (Throwable error) {
            log.warn("事件成片恢复队列失败：{}", error.toString());
        }
    }

    @PreDestroy
    public void shutdown() {
        worker.shutdownNow();
        try {
            worker.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ===================== 自动成片 =====================

    /** 事件变化回调：新增 / 合并 / AI 精化。只做入队与轻量登记，不阻塞事件写锁。 */
    void onEventChanged(AlarmEvent event) {
        try {
            if (event == null || !supportsClip(event)) {
                return;
            }
            ClipSettings cfg = settingsStore.clipSettings();
            if (!cfg.enabled() || !cfg.auto()) {
                return;
            }
            // 仅当存在/预期存在录像时才自动生成，避免未开自动录像时给每个事件留下失败记录
            if ((PRESENCE_TYPES.contains(event.type()) || !settingsStore.motion().autoRecord())
                    && !recordings.isRecording(event.did())
                    && !recordings.isPersistentRecording(event.did())) {
                return;
            }
            long desiredStart = event.createdAt() - cfg.preMs();
            long desiredEnd = event.createdAt() + cfg.postMs();
            ClipRecord old = clips.get(event.id()).orElse(null);
            if (old != null) {
                if (ClipStore.STATUS_FAILED.equals(old.status())) {
                    return; // 自动任务不无限重试，用户可手动重试
                }
                if (ClipStore.STATUS_READY.equals(old.status())
                        && old.startMs() <= desiredStart + 1500
                        && old.endMs() >= desiredEnd - 1500) {
                    return; // 已有片段覆盖当前窗口
                }
                if ((ClipStore.STATUS_QUEUED.equals(old.status())
                        || ClipStore.STATUS_GENERATING.equals(old.status()))
                        && old.startMs() == desiredStart && old.endMs() == desiredEnd) {
                    return;
                }
            }
            long now = clock.millis();
            String rel = old != null && !old.file().isBlank()
                    ? old.file() : clips.relPathFor(event.id(), event.deviceName(), event.did(), event.createdAt());
            ClipRecord queuedRec = new ClipRecord(event.id(), event.did(), rel,
                    ClipStore.STATUS_QUEUED, desiredStart, desiredEnd, 0L, 0L, "",
                    old == null ? now : old.createdAt(), now);
            clips.put(queuedRec);
            scheduleJob(event.id(), 0L);
        } catch (Throwable t) {
            log.warn("事件成片入队异常 eventId={}: {}", event == null ? null : event.id(), t.toString());
        }
    }

    private static boolean supportsClip(AlarmEvent event) {
        return CLIP_TYPES.contains(event.type()) || PRESENCE_TYPES.contains(event.type());
    }

    void onEventDeleted(long eventId) {
        try {
            clips.remove(eventId);
        } catch (Throwable t) {
            log.debug("事件删除时清理片段异常 eventId={}: {}", eventId, t.toString());
        }
    }

    // ===================== 按需成片 / 查询 / 删除 =====================

    /** 手动请求生成 / 重新生成；返回片段记录。 */
    public synchronized Map<String, Object> requestClip(long eventId, Integer preSec,
                                                        Integer postSec, boolean force) {
        ClipSettings cfg = settingsStore.clipSettings();
        if (!cfg.enabled()) {
            throw ApiException.badRequest("事件成片功能已关闭，请先在设置中开启");
        }
        AlarmEvent event = events.find(eventId)
                .orElseThrow(() -> ApiException.notFound("事件不存在：id=" + eventId));
        if (!supportsClip(event)) {
            throw ApiException.badRequest("该事件类型没有可用录像，无法生成片段");
        }
        ClipRecord old = clips.get(eventId).orElse(null);
        if (old != null && !force
                && (ClipStore.STATUS_READY.equals(old.status())
                || ClipStore.STATUS_QUEUED.equals(old.status())
                || ClipStore.STATUS_GENERATING.equals(old.status()))) {
            return statusMap(eventId);
        }
        int pre = preSec == null ? cfg.preSec() : preSec;
        int post = postSec == null ? cfg.postSec() : postSec;
        if (pre < 0 || pre > 60) {
            throw ApiException.badRequest("preSec 必须在 0..60 秒之间");
        }
        if (post < 5 || post > 120) {
            throw ApiException.badRequest("postSec 必须在 5..120 秒之间");
        }
        long start = event.createdAt() - pre * 1000L;
        long end = event.createdAt() + post * 1000L;
        long now = clock.millis();
        String rel = clips.relPathFor(eventId, event.deviceName(), event.did(), event.createdAt());
        ClipRecord rec = new ClipRecord(eventId, event.did(), rel, ClipStore.STATUS_QUEUED,
                start, end, 0L, 0L, "", old == null ? now : old.createdAt(), now);
        clips.put(rec);
        Map<String, Object> queued = statusMap(eventId);
        scheduleJob(eventId, 0L);
        return queued;
    }

    /** 片段状态快照，供事件列表与状态接口使用。 */
    public Map<String, Object> statusMap(long eventId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventId", eventId);
        Optional<ClipRecord> opt = clips.get(eventId);
        if (opt.isEmpty()) {
            m.put("status", "none");
            m.put("clipUrl", "");
            m.put("durationMs", 0L);
            m.put("error", "");
            return m;
        }
        ClipRecord c = opt.get();
        m.put("status", c.status());
        m.put("clipUrl", ClipStore.STATUS_READY.equals(c.status())
                ? "/api/events/" + eventId + "/clip" : "");
        m.put("startMs", c.startMs());
        m.put("endMs", c.endMs());
        m.put("durationMs", c.durationMs());
        m.put("size", c.size());
        m.put("error", c.error() == null ? "" : c.error());
        m.put("updatedAt", c.updatedAt());
        return m;
    }

    /** 删除片段（含文件）；返回是否删除。 */
    public synchronized boolean deleteClip(long eventId) {
        return clips.remove(eventId);
    }

    /** 取已就绪片段文件；未就绪/文件丢失返回 null。 */
    public File readyFile(long eventId) {
        ClipRecord c = clips.get(eventId).orElse(null);
        if (c == null || !ClipStore.STATUS_READY.equals(c.status())) {
            return null;
        }
        Path p = clips.filePath(c.file());
        return p != null && Files.isRegularFile(p) ? p.toFile() : null;
    }

    // ===================== 任务执行 =====================

    private void scheduleJob(long eventId, long delayMs) {
        if (!pending.add(eventId)) {
            return;
        }
        worker.schedule(() -> runJob(eventId), Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    private void runJob(long eventId) {
        boolean retry;
        long delay = 3000L;
        try {
            Object[] r = process(eventId);
            retry = (Boolean) r[0];
            delay = (Long) r[1];
        } catch (Throwable t) {
            log.warn("事件成片任务异常 eventId={}: {}", eventId, t.toString());
            markFailed(eventId, "EXPORT_FAILED: " + t.getMessage());
            retry = false;
        }
        if (retry) {
            worker.schedule(() -> runJob(eventId), Math.max(300L, delay), TimeUnit.MILLISECONDS);
        } else {
            pending.remove(eventId);
        }
    }

    /** 执行一次任务；返回 {boolean retry, long delayMs}。 */
    Object[] process(long eventId) {
        ClipRecord rec = clips.get(eventId).orElse(null);
        if (rec == null) {
            return new Object[]{false, 0L};
        }
        AlarmEvent event = events.find(eventId).orElse(null);
        if (event == null) {
            clips.remove(eventId);
            return new Object[]{false, 0L};
        }
        ClipSettings cfg = settingsStore.clipSettings();
        if (!cfg.enabled()) {
            markFailedRecord(rec, "成片功能已关闭");
            return new Object[]{false, 0L};
        }
        long now = clock.millis();
        long desiredStart = rec.startMs();
        long desiredEnd = rec.endMs();
        if (now < desiredEnd) {
            ClipRecord gen = new ClipRecord(rec.eventId(), rec.did(), rec.file(),
                    ClipStore.STATUS_GENERATING, rec.startMs(), rec.endMs(), 0L, 0L,
                    "", rec.createdAt(), now);
            clips.put(gen);
            return new Object[]{true, Math.min(3000L, Math.max(500L, desiredEnd - now + 200L))};
        }
        // 目标结束时间已过：查已有录像分段
        VideoExportService.ExportPlan plan;
        try {
            plan = exportService.planRange(event.did(), desiredStart, desiredEnd);
        } catch (ApiException ex) {
            long deadline = desiredEnd + settingsStore.motion().recordTailMs() + 60_000L;
            if (now < deadline) {
                markGenerating(rec, now);
                return new Object[]{true, 3000L};
            }
            markFailedRecord(rec, "NO_RECORDING: 该时间范围内没有可用录像");
            return new Object[]{false, 0L};
        } catch (Exception ex) {
            markFailedRecord(rec, "EXPORT_FAILED: " + ex.getMessage());
            return new Object[]{false, 0L};
        }
        long deadline = desiredEnd + settingsStore.motion().recordTailMs() + 60_000L;
        if (plan.clippedEndMs() < desiredEnd - 1500 && now < deadline) {
            markGenerating(rec, now);
            return new Object[]{true, 3000L};
        }
        ClipRecord baseline = markGenerating(rec, now);
        File export = null;
        try {
            export = exportService.createExportFile(plan);
            ClipRecord cur = clips.get(eventId).orElse(null);
            AlarmEvent curEvent = events.find(eventId).orElse(null);
            if (cur == null || curEvent == null) {
                exportService.deleteQuietly(export);
                return new Object[]{false, 0L};
            }
            if (cur.updatedAt() != baseline.updatedAt()
                    || cur.startMs() != baseline.startMs() || cur.endMs() != baseline.endMs()) {
                exportService.deleteQuietly(export); // 目标窗口已被合并事件更新，按新窗口重跑
                return new Object[]{true, 300L};
            }
            Path dest = clips.filePath(cur.file());
            if (dest == null) {
                exportService.deleteQuietly(export);
                markFailedRecord(cur, "片段路径非法");
                return new Object[]{false, 0L};
            }
            Files.createDirectories(dest.getParent());
            Files.deleteIfExists(dest);
            try {
                Files.move(export.toPath(), dest, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException crossDevice) {
                Files.copy(export.toPath(), dest, StandardCopyOption.REPLACE_EXISTING);
                exportService.deleteQuietly(export);
            }
            long size = Files.size(dest);
            long clippedStart = plan.clippedStartMs();
            long clippedEnd = plan.clippedEndMs();
            ClipRecord ready = new ClipRecord(eventId, curEvent.did(), cur.file(),
                    ClipStore.STATUS_READY, clippedStart, clippedEnd,
                    Math.max(0L, clippedEnd - clippedStart), size, "",
                    cur.createdAt(), clock.millis());
            clips.put(ready);
            log.info("[{}] 事件 {} 独立成片完成（{}ms，{}KB）", curEvent.did(), eventId,
                    ready.durationMs(), size / 1024);
            return new Object[]{false, 0L};
        } catch (Exception ex) {
            if (export != null) {
                exportService.deleteQuietly(export);
            }
            markFailed(eventId, "EXPORT_FAILED: " + ex.getMessage());
            return new Object[]{false, 0L};
        }
    }

    private ClipRecord markGenerating(ClipRecord rec, long now) {
        ClipRecord gen = new ClipRecord(rec.eventId(), rec.did(), rec.file(),
                ClipStore.STATUS_GENERATING, rec.startMs(), rec.endMs(),
                rec.durationMs(), rec.size(), rec.error(), rec.createdAt(), now);
        clips.put(gen);
        return gen;
    }

    private void markFailed(long eventId, String error) {
        ClipRecord rec = clips.get(eventId).orElse(null);
        if (rec != null) {
            markFailedRecord(rec, error);
        }
    }

    private void markFailedRecord(ClipRecord rec, String error) {
        clips.put(new ClipRecord(rec.eventId(), rec.did(), rec.file(),
                ClipStore.STATUS_FAILED, rec.startMs(), rec.endMs(),
                0L, 0L, error == null ? "" : error, rec.createdAt(), clock.millis()));
    }

    private void gcSafe() {
        try {
            int evicted = clips.collectGarbage(events.ids(),
                    settingsStore.clipSettings().maxTotalBytes());
            if (evicted > 0) {
                log.info("事件片段清理完成：删除 {} 条（含孤儿与超配额）", evicted);
            }
        } catch (Throwable t) {
            log.warn("事件片段垃圾回收异常：{}", t.toString());
        }
    }
}
