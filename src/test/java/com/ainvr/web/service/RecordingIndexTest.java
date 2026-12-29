package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.web.config.NvrProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v2.3.1 第三十一轮（性能攻坚）：录像分段内存索引的回归验证。
 *
 * <p>背景：24/7 连续录像目录积累上万分段，原实现 list/timeline/dashboard 每次全目录
 * listFiles + 逐文件 stat，NAS 上秒级阻塞（概览每 30s 扫一遍、回放页每次打开都扫）。
 * 索引化后 API 读内存；目录 mtime 变化触发同步重扫，后台 30s 刷新兜底。</p>
 *
 * <p>本测试锁三条关键行为：新文件写入后 list <b>立即</b>可见（目录 mtime 检测）、
 * 删除后立即消失（直接维护索引）、timeline 读索引结果与文件名解析一致。</p>
 */
class RecordingIndexTest {

    private static final String A = "rec-1072813513-001-20261111-120000.mp4";
    private static final String B = "rec-1072813513-002-20261111-120200.mp4";
    private static final String C = "rec-1058566341-003-20261111-120400.mp4";

    @TempDir
    Path dir;

    private RecordingService service;

    @BeforeEach
    void setUp() throws Exception {
        Files.write(dir.resolve(A), "AAA-1".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve(B), "BBB-22".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve(C), "CCC-333".getBytes(StandardCharsets.UTF_8));
        NvrProperties props = new NvrProperties();
        props.setRecordingDir(dir.toString());
        AppSettingsStore settings = Mockito.mock(AppSettingsStore.class);
        Mockito.when(settings.recordingDir()).thenReturn(dir.toString());
        service = new RecordingService(props, null, null, null, settings);
        awaitIndex(service);
    }

    @AfterEach
    void shutdown() {
        service.stopAll();
    }

    /** 第三十三轮：构造器改为异步建索引，测试须等待首次构建完成再断言。 */
    private void awaitIndex(RecordingService svc) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!svc.isIndexReady() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(svc.isIndexReady(), "录像索引应在 5s 内构建完成");
    }

    private void setMtime(String name, long ms) throws IOException {
        Files.setLastModifiedTime(dir.resolve(name), FileTime.from(ms, TimeUnit.MILLISECONDS));
    }

    @Test
    void 新文件写入后list立即可见() throws IOException {
        List<Map<String, Object>> first = service.list(null);
        assertEquals(3, first.size());

        // 模拟封段产生新分段：写文件 → list() 必须立即看到（目录 mtime 检测触发同步重扫）
        String fresh = "rec-1072813513-004-20261111-120600.mp4";
        Files.write(dir.resolve(fresh), "NEW".getBytes(StandardCharsets.UTF_8));
        List<Map<String, Object>> second = service.list(null);
        assertEquals(4, second.size());
        assertTrue(second.stream().anyMatch(m -> fresh.equals(m.get("name"))));
    }

    @Test
    void 删除后索引同步更新() throws IOException {
        service.delete(A);
        List<Map<String, Object>> out = service.list(null);
        assertEquals(2, out.size());
        assertFalse(out.stream().anyMatch(m -> A.equals(m.get("name"))));
    }

    @Test
    void list按did过滤且带path与size() throws IOException {
        List<Map<String, Object>> out = service.list("1058566341");
        assertEquals(1, out.size());
        Map<String, Object> m = out.get(0);
        assertEquals(C, m.get("name"));
        assertEquals(7L, ((Number) m.get("size")).longValue());
        assertEquals(dir.resolve(C).toAbsolutePath().toString(), m.get("path"));
        assertEquals(false, m.get("recording"));
    }

    @Test
    void timeline按天聚合且时长按相邻间隔推断() throws IOException {
        setMtime(A, 0);
        setMtime(B, 60_000);
        setMtime(C, 120_000);
        Map<String, Object> out = service.timeline("1072813513", "2026-11-11");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> segs = (List<Map<String, Object>>) out.get("segments");
        assertEquals(2, segs.size());
        // A(12:00:00)→B(12:02:00) 相邻间隔 120s 且不超过 MERGE_GAP_MS：A 的时长取间隔
        assertEquals(120_000L, segs.get(0).get("durMs"));
        // B 是末段：按 lastModified-startMs 推断
        assertTrue(((Number) segs.get(1).get("durMs")).longValue() > 0);
    }

    @Test
    void 分层目录录像按摄像头日期索引且可解析定位() throws Exception {
        Path nestedRoot = dir.resolve("nested");
        Path cameraDay = nestedRoot.resolve("客厅监控").resolve("2026-12-29");
        Files.createDirectories(cameraDay);
        String nestedName = "rec-1072813513-010-20261229-120000.mp4";
        Files.write(cameraDay.resolve(nestedName), "NESTED".getBytes(StandardCharsets.UTF_8));
        NvrProperties props = new NvrProperties();
        props.setRecordingDir(nestedRoot.toString());
        AppSettingsStore settings = Mockito.mock(AppSettingsStore.class);
        Mockito.when(settings.recordingDir()).thenReturn(nestedRoot.toString());
        RecordingService svc = new RecordingService(props, null, null, null, settings);
        awaitIndex(svc);
        List<Map<String, Object>> out = svc.list(null);
        assertEquals(1, out.size());
        assertEquals(nestedName, out.get(0).get("name"));
        assertEquals(cameraDay.resolve(nestedName).toAbsolutePath().toString(), out.get(0).get("path"),
                "列表绝对路径应指向 摄像头/日期 子目录");
        Map<String, Object> tl = svc.timeline("1072813513", "2026-12-29");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> segs = (List<Map<String, Object>>) tl.get("segments");
        assertEquals(1, segs.size());
        assertEquals(nestedName, segs.get(0).get("name"));
        assertEquals(cameraDay.resolve(nestedName).toFile().getCanonicalFile(),
                svc.resolveFile(nestedName).getCanonicalFile());
        svc.delete(nestedName);
        assertFalse(Files.exists(cameraDay.resolve(nestedName)));
        svc.stopAll();
    }

    @Test
    void 目录切换后索引重建() throws Exception {
        service.list(null); // 建立旧目录索引
        Path dir2 = dir.resolve("second");
        Files.createDirectories(dir2);
        String name = "rec-1149849923-001-20261112-090000.mp4";
        Files.write(dir2.resolve(name), "D".getBytes(StandardCharsets.UTF_8));
        assertEquals(1L, service.updateRecordingDir(dir2.toString()).get("recordingCount"));
        List<Map<String, Object>> out = service.list(null);
        assertEquals(1, out.size());
        assertEquals(name, out.get(0).get("name"));
        assertEquals(dir2.resolve(name).toRealPath(), service.resolveFile(name).toPath().toRealPath());
        assertTrue(service.list("1072813513").isEmpty());
        assertTrue(Files.exists(dir.resolve(A)));
    }

    @Test
    void refreshPublishesWholeSnapshotsAndUpdatedSizes() throws Exception {
        RecordingIndex index = new RecordingIndex(dir.toFile());
        index.refresh();
        assertEquals(7L, index.list("1058566341", Set.of()).get(0).get("size"));
        Files.writeString(dir.resolve(C), "updated!");
        CompletableFuture<Void> refreshing = CompletableFuture.runAsync(() -> {
            for (int pass = 0; pass < 40; pass++) {
                index.refresh();
            }
        });
        for (int pass = 0; pass < 100; pass++) {
            assertEquals(Set.of(A, B, C), index.snapshot(false).keySet());
        }
        refreshing.get(5, TimeUnit.SECONDS);
        assertEquals(8L, index.list("1058566341", Set.of()).get(0).get("size"));
    }

    @Test
    void segmentCallbacksInvalidateListAndLeavePriorSnapshotsIntact() {
        RecordingIndex index = new RecordingIndex(dir.toFile());
        index.refresh();
        var before = index.snapshot(false);
        assertEquals(7L, index.list("1058566341", Set.of()).get(0).get("size"));
        index.onSegmentClose(C, dir.resolve(C).toFile(), 21L, 100L);
        assertEquals(21L, index.list("1058566341", Set.of()).get(0).get("size"));
        assertEquals(7L, before.get(C).size());
    }

    @Test
    void directorySwitchStopsCleanupAlreadyScanningOldRoot() throws Exception {
        setMtime(A, 0);
        RecordingIndex index = new RecordingIndex(dir.toFile());
        RecordingRetention retention = new RecordingRetention(index, () -> {
            index.retire();
            return Set.of();
        });
        assertEquals(0, retention.expired(1));
        assertEquals(0, retention.overLimit(1));
        assertTrue(Files.exists(dir.resolve(A)));
    }

    @Test
    void nestedCleanupInvalidatesListWithoutRootTimestampChange() throws Exception {
        Path nested = Files.createDirectories(dir.resolve("客厅").resolve("2026-11-11"));
        Path expired = Files.writeString(nested.resolve("rec-d1-001-20261111-080000.mp4"), "old");
        Path excess = Files.writeString(nested.resolve("rec-d1-002-20261111-080200.mp4"), "new");
        Files.setLastModifiedTime(expired, FileTime.fromMillis(100));
        Files.setLastModifiedTime(excess, FileTime.fromMillis(System.currentTimeMillis() - 60_000));
        RecordingIndex index = new RecordingIndex(dir.toFile());
        index.refresh();
        RecordingRetention retention = new RecordingRetention(index, Set::of);
        assertEquals(2, index.list("d1", Set.of()).size());
        assertEquals(1, retention.expired(7));
        assertEquals(1, index.list("d1", Set.of()).size());
        assertEquals(1, retention.overLimit(18));
        assertTrue(index.list("d1", Set.of()).isEmpty());
    }
}
