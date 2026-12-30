package com.ainvr.web.api;

import com.ainvr.store.ClipStore;
import com.ainvr.store.ClipStore.ClipRecord;
import com.ainvr.store.EventStore;
import com.ainvr.store.EventStore.AlarmEvent;
import com.ainvr.store.EventStore.Filter;
import com.ainvr.store.EventStore.Page;
import com.ainvr.web.service.EventIdentities;
import com.ainvr.web.service.SnapshotArchiveService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 告警事件查询与处理接口。位于 {@code /api/**}，自动受访问密码门禁保护；事件快照供
 * {@code <img>} 使用时可走 {@code ?__ainvr_t=<token>}（与 HLS 一致的令牌通道）。
 *
 * <p>本阶段只提供 API 与服务端存储，不含界面；运动侦测默认关闭，需通过
 * {@code PUT /api/motion/config} 打开。</p>
 */
@RestController
@RequestMapping("/api")
public class EventsController {

    private static final Map<String, String> TYPE_NAMES = Map.ofEntries(
            Map.entry("motion", "运动侦测"),
            Map.entry("record", "自动录像"),
            Map.entry("person", "AI 人形检测"),
            Map.entry("stationary", "静止人员"),
            Map.entry("loitering", "长时间滞留"),
            Map.entry("vehicle", "AI 车辆检测"),
            Map.entry("pet", "AI 宠物检测"),
            Map.entry("other", "AI 其他目标"),
            Map.entry("offline", "设备离线"),
            Map.entry("reconnect", "设备重连"),
            Map.entry("alarm", "设备告警"));

    /**
     * 事件页批量操作上限。v1.2.15 起批量删除/标记改为「单次原子重写日志」，
     * 不再是每删一条追加一行，因此上限从 200 放宽到 5000，可一次选中整页甚至全库。
     */
    private static final int MAX_BATCH = 5000;

    private final EventStore store;
    private final SnapshotArchiveService archiveService;
    private final ClipStore clipStore;

    public EventsController(EventStore store, SnapshotArchiveService archiveService,
                            ClipStore clipStore) {
        this.store = store;
        this.archiveService = archiveService;
        this.clipStore = clipStore;
    }

    /**
     * 倒序分页查询，支持设备 / 单类型 / 多类型 / 已处理 / 日期 / 时间区间 /
     * 关键词 / 有快照 / 有独立成片 筛选与排序，并返回 facets 计数。
     */
    @GetMapping("/events")
    public Map<String, Object> list(@RequestParam(name = "did", required = false) String did,
                                    @RequestParam(name = "type", required = false) String type,
                                    @RequestParam(name = "types", required = false) String types,
                                    @RequestParam(name = "handled", required = false) Boolean handled,
                                    @RequestParam(name = "date", required = false) String date,
                                    @RequestParam(name = "fromMs", required = false) Long fromMs,
                                    @RequestParam(name = "toMs", required = false) Long toMs,
                                    @RequestParam(name = "q", required = false) String q,
                                    @RequestParam(name = "hasSnapshot", required = false) Boolean hasSnapshot,
                                    @RequestParam(name = "hasClip", required = false) String hasClip,
                                    @RequestParam(name = "identity", required = false) String identity,
                                    @RequestParam(name = "sort", defaultValue = "time_desc") String sort,
                                    @RequestParam(name = "limit", defaultValue = "20") int limit,
                                    @RequestParam(name = "offset", defaultValue = "0") int offset) {
        Filter f = Filter.search(did, type, parseTypes(types), handled, date,
                fromMs, toMs, q, hasSnapshot, sort, limit, offset);
        List<AlarmEvent> matched = store.filter(f);
        Boolean clipWanted = parseBoolish(hasClip);
        if (clipWanted != null) {
            List<AlarmEvent> filtered = new ArrayList<>();
            for (AlarmEvent e : matched) {
                if (isClipReady(e.id()) == clipWanted) {
                    filtered.add(e);
                }
            }
            matched = filtered;
        }
        if (identity != null && !identity.isBlank()) {
            matched = filterByIdentity(matched, identity);
        }
        int total = matched.size();
        int lim = Math.max(1, Math.min(200, limit));
        int off = Math.max(0, offset);
        List<Map<String, Object>> items = new ArrayList<>();
        if (off < total) {
            int end = Math.min(total, off + lim);
            for (AlarmEvent e : matched.subList(off, end)) {
                items.add(present(e));
            }
        }
        Map<String, Object> facets = facetsOf(matched);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("list", items);
        m.put("total", total);
        m.put("limit", lim);
        m.put("offset", off);
        m.put("facets", facets);
        return m;
    }

    private static List<String> parseTypes(String types) {
        List<String> out = new ArrayList<>();
        if (types == null || types.isBlank()) {
            return out;
        }
        for (String t : types.split(",")) {
            String v = t.trim();
            if (!v.isEmpty() && !out.contains(v)) {
                out.add(v);
            }
        }
        return out;
    }

    /** hasClip 参数兼容 true/false/1/0/ready/none；空白或非法返回 null（不过滤）。 */
    private static Boolean parseBoolish(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        String s = v.trim().toLowerCase(java.util.Locale.ROOT);
        if ("true".equals(s) || "1".equals(s) || "ready".equals(s)) {
            return true;
        }
        if ("false".equals(s) || "0".equals(s) || "none".equals(s)) {
            return false;
        }
        return null;
    }

    private boolean isClipReady(long eventId) {
        return clipStore.get(eventId).map(ClipRecord::ready).orElse(false);
    }

    /** 按身份筛选：匹配已识别身份 id 或名称（支持逗号分隔多个；忽略大小写）。 */
    private static List<AlarmEvent> filterByIdentity(List<AlarmEvent> events, String identity) {
        List<String> wanted = new ArrayList<>();
        for (String s : identity.split(",")) {
            String v = s.trim();
            if (!v.isEmpty()) {
                wanted.add(v);
            }
        }
        if (wanted.isEmpty()) {
            return events;
        }
        List<AlarmEvent> out = new ArrayList<>();
        for (AlarmEvent e : events) {
            if (matchesIdentity(e, wanted)) {
                out.add(e);
            }
        }
        return out;
    }

    private static boolean matchesIdentity(AlarmEvent e, List<String> wanted) {
        for (EventIdentities.Item it : EventIdentities.list(e)) {
            for (String w : wanted) {
                if (w.equalsIgnoreCase(it.name()) || (!it.id().isEmpty() && w.equalsIgnoreCase(it.id()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private Map<String, Object> facetsOf(List<AlarmEvent> matched) {
        int unhandled = 0;
        int withClip = 0;
        Map<String, Integer> byType = new LinkedHashMap<>();
        Map<String, Integer> byDid = new LinkedHashMap<>();
        Map<String, Integer> byIdentity = new LinkedHashMap<>();
        for (AlarmEvent e : matched) {
            if (!e.handled()) {
                unhandled++;
            }
            if (isClipReady(e.id())) {
                withClip++;
            }
            byType.merge(e.type(), 1, Integer::sum);
            byDid.merge(e.did(), 1, Integer::sum);
            for (String name : EventIdentities.names(e)) {
                byIdentity.merge(name, 1, Integer::sum);
            }
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("byType", byType);
        f.put("byDid", byDid);
        f.put("byIdentity", byIdentity);
        f.put("unhandled", unhandled);
        f.put("withClip", withClip);
        return f;
    }

    /** 首页概览聚合。 */
    @GetMapping("/events/stats")
    public Map<String, Object> stats() {
        return store.stats();
    }

    public record IdentityActivity(String identityId, String identityName, String kind, long lastSeenMs,
                                   String deviceName, String did, int todayCount, int eventCount) {
    }

    @GetMapping("/events/identity-activity")
    public Map<String, List<IdentityActivity>> identityActivity() {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        long start = today.atStartOfDay(zone).toInstant().toEpochMilli();
        long end = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
        Map<String, IdentityActivity> activity = new HashMap<>();
        Set<String> counted = new HashSet<>();
        for (AlarmEvent event : store.eventsWithDetections()) {
            counted.clear();
            boolean isToday = event.createdAt() >= start && event.createdAt() < end;
            for (var detection : event.detections()) {
                if (detection == null || !Boolean.TRUE.equals(detection.get("known"))) {
                    continue;
                }
                String id = Objects.toString(detection.get("identityId"), "").trim();
                if (id.isEmpty() || !counted.add(id)) {
                    continue;
                }
                IdentityActivity previous = activity.get(id);
                boolean latest = previous == null || event.createdAt() >= previous.lastSeenMs();
                activity.put(id, new IdentityActivity(id,
                        latest ? Objects.toString(detection.get("identityName"), "").trim() : previous.identityName(),
                        latest ? Objects.toString(detection.get("identityKind"), "") : previous.kind(),
                        latest ? event.createdAt() : previous.lastSeenMs(),
                        latest ? event.deviceName() : previous.deviceName(),
                        latest ? event.did() : previous.did(),
                        (previous == null ? 0 : previous.todayCount()) + (isToday ? 1 : 0),
                        previous == null ? 1 : previous.eventCount() + 1));
            }
        }
        return Map.of("items", activity.values().stream()
                .sorted(Comparator.comparingLong(IdentityActivity::lastSeenMs).reversed()
                        .thenComparing(IdentityActivity::identityId))
                .toList());
    }

    /**
     * 首页摄像头卡片：一次返回每台设备最近若干条有画面快照的事件。
     * 返回 {@code {did: [event, ...]}}，避免每张卡片各发一次请求；纯色灰屏快照已剔除。
     */
    @GetMapping("/events/recent")
    public Map<String, Object> recent(@RequestParam(name = "perDevice", defaultValue = "3") int perDevice) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<AlarmEvent>> en : store.recentWithSnapshots(perDevice).entrySet()) {
            List<Map<String, Object>> items = new ArrayList<>();
            for (AlarmEvent e : en.getValue()) {
                items.add(present(e));
            }
            if (!items.isEmpty()) {
                out.put(en.getKey(), items);
            }
        }
        return out;
    }

    public record HandledRequest(Boolean handled) {
    }

    /**
     * v2.3.1 按事件反查归档快照的绝对路径（飞牛桌面内「在文件管理中打开」用）。
     * 归档未启用 / 类型不命中 / 文件尚不存在时返回 404 语义的空 ok=false。
     */
    @GetMapping("/events/{id}/archive-path")
    public Map<String, Object> archivePath(@PathVariable long id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("path", "");
        archiveService.archivedPathOf(id).ifPresent(p -> {
            m.put("ok", true);
            m.put("path", p.toString());
        });
        return m;
    }

    /** 标记已处理 / 取消处理。 */
    @PutMapping("/events/{id}")
    public Map<String, Object> markHandled(@PathVariable long id,
                                           @RequestBody(required = false) HandledRequest req) {
        boolean handled = req == null || req.handled() == null || req.handled();
        AlarmEvent e = store.markHandled(id, handled)
                .orElseThrow(() -> ApiException.notFound("事件不存在：id=" + id));
        return present(e);
    }

    /** 删除单条事件（含其快照文件）。 */
    @DeleteMapping("/events/{id}")
    public Map<String, Object> delete(@PathVariable long id) {
        if (!store.delete(id)) {
            throw ApiException.notFound("事件不存在：id=" + id);
        }
        return Map.of("deleted", id);
    }

    public record IdsRequest(List<Long> ids) {
    }

    /** 事件页批量标记已处理 / 取消处理。 */
    @PutMapping("/events/batch/handled")
    public Map<String, Object> markHandledBatch(
            @RequestParam(name = "handled", defaultValue = "true") boolean handled,
            @RequestBody(required = false) IdsRequest req) {
        List<Long> ids = batchIds(req);
        int n = store.markHandledBatch(ids, handled);
        return Map.of("updated", n, "handled", handled);
    }

    /** 事件页批量删除（含各自快照，单次原子重写日志）。 */
    @PostMapping("/events/batch/delete")
    public Map<String, Object> deleteBatch(@RequestBody(required = false) IdsRequest req) {
        List<Long> ids = batchIds(req);
        int n = store.deleteBatch(ids);
        return Map.of("deleted", n, "remaining", store.size());
    }

    /** v1.2.15 清空事件：条件全空为全量清空，否则只清当前筛选结果。 */
    public record ClearRequest(String confirm, String did, String type, Boolean handled,
                               String date, Long fromMs, Long toMs, List<String> types,
                               String q, Boolean hasSnapshot, Boolean hasClip, String identity) {
    }

    /**
     * 一次清空全部（或当前筛选下的）事件告警及其快照。
     *
     * <p>显式要求 {@code confirm=CLEAR}，避免脚本/误触直接抹掉全库；操作沿用访问密码门禁。
     * 服务端内部单次重写日志，不随事件条数产生 N 次文件写入。</p>
     */
    @PostMapping("/events/clear")
    public Map<String, Object> clear(@RequestBody(required = false) ClearRequest req) {
        if (req == null || !"CLEAR".equals(req.confirm())) {
            throw ApiException.badRequest("清空事件需要显式确认参数");
        }
        Filter f = Filter.search(req.did(), req.type(), req.types(), req.handled(), req.date(),
                req.fromMs(), req.toMs(), req.q(), req.hasSnapshot(), "time_desc", 1, 0);
        boolean hasIdentity = req.identity() != null && !req.identity().isBlank();
        boolean all = !f.hasAnyCondition() && req.hasClip() == null && !hasIdentity;
        int deleted;
        if (req.hasClip() != null || hasIdentity) {
            List<AlarmEvent> scope = store.filter(f);
            if (hasIdentity) {
                scope = filterByIdentity(scope, req.identity());
            }
            List<Long> ids = new ArrayList<>();
            for (AlarmEvent e : scope) {
                if (req.hasClip() == null || isClipReady(e.id()) == req.hasClip()) {
                    ids.add(e.id());
                }
            }
            deleted = store.deleteBatch(ids);
        } else {
            deleted = store.clearMatching(all ? null : f);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", deleted);
        m.put("remaining", store.size());
        m.put("scope", all ? "all" : "filtered");
        return m;
    }

    /** v1.2.16 一键清理历史糊屏事件（残缺帧 / 纯色灰屏），需显式确认。 */
    public record PurgeBrokenRequest(String confirm) {
    }

    @PostMapping("/events/purge-broken")
    public Map<String, Object> purgeBroken(@RequestBody(required = false) PurgeBrokenRequest req) {
        if (req == null || !"PURGE".equals(req.confirm())) {
            throw ApiException.badRequest("清理糊屏事件需要显式确认参数");
        }
        int deleted = store.purgeBrokenSnapshots();
        return Map.of("deleted", deleted, "remaining", store.size());
    }

    private static List<Long> batchIds(IdsRequest req) {
        if (req == null || req.ids() == null || req.ids().isEmpty()) {
            throw ApiException.badRequest("请先选择事件");
        }
        Set<Long> seen = new LinkedHashSet<>();
        for (Long id : req.ids()) {
            if (id != null) {
                seen.add(id);
            }
        }
        if (seen.isEmpty()) {
            throw ApiException.badRequest("请先选择事件");
        }
        if (seen.size() > MAX_BATCH) {
            throw ApiException.badRequest("单次最多处理 " + MAX_BATCH + " 条事件，请分批操作");
        }
        return new ArrayList<>(seen);
    }

    /** 事件快照 JPEG；无快照时返回 404。 */
    @GetMapping("/events/{id}/snapshot")
    public ResponseEntity<byte[]> snapshot(@PathVariable long id) throws IOException {
        byte[] jpeg = store.snapshot(id);
        if (jpeg == null) {
            throw ApiException.notFound("该事件没有可用快照：id=" + id);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate")
                .contentLength(jpeg.length)
                .body(jpeg);
    }

    private Map<String, Object> present(AlarmEvent e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.id());
        m.put("did", e.did());
        m.put("deviceName", e.deviceName());
        m.put("type", e.type());
        m.put("typeName", TYPE_NAMES.getOrDefault(e.type(), e.type()));
        m.put("level", e.level());
        m.put("title", e.title());
        m.put("score", e.score());
        m.put("createdAt", e.createdAt());
        m.put("handled", e.handled());
        m.put("handledAt", e.handledAt());
        m.put("detections", e.detections());
        m.put("identities", EventIdentities.toMaps(EventIdentities.list(e)));
        m.put("identityNames", EventIdentities.names(e));
        m.put("repeat", e.repeat());
        m.put("snapshotUrl", EventStore.snapshotUrl(e));
        ClipRecord clip = clipStore.get(e.id()).orElse(null);
        m.put("clipStatus", clip == null ? "none" : clip.status());
        m.put("clipUrl", clip != null && clip.ready() ? "/api/events/" + e.id() + "/clip" : "");
        m.put("clipDurationMs", clip == null ? 0L : clip.durationMs());
        m.put("clipStartMs", clip == null ? 0L : clip.startMs());
        m.put("clipEndMs", clip == null ? 0L : clip.endMs());
        m.put("clipError", clip == null || clip.error() == null ? "" : clip.error());
        return m;
    }
}
