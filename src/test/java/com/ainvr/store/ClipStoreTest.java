package com.ainvr.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 事件片段元数据存储：持久化、删除文件与配额/孤儿清理。 */
class ClipStoreTest {

    @TempDir
    Path dir;

    @Test
    void persistsAcrossRestartAndRemovesFile() throws Exception {
        ClipStore store = new ClipStore(dir);
        String rel = store.relPathFor(7, "客厅", "d1", System.currentTimeMillis());
        Path file = store.filePath(rel);
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[]{1, 2, 3, 4});
        ClipStore.ClipRecord rec = new ClipStore.ClipRecord(7, "d1", rel,
                ClipStore.STATUS_READY, 1000, 5000, 4000, 4, "", 1000, 2000);
        store.put(rec);

        ClipStore reloaded = new ClipStore(dir);
        assertEquals(ClipStore.STATUS_READY, reloaded.get(7).orElseThrow().status());
        assertEquals(rel, reloaded.get(7).orElseThrow().file());

        assertTrue(reloaded.remove(7));
        assertFalse(Files.exists(file));
        assertTrue(new ClipStore(dir).get(7).isEmpty());
    }

    @Test
    void garbageCollectsOrphansMissingFilesAndOverQuota() throws Exception {
        ClipStore store = new ClipStore(dir);
        long now = System.currentTimeMillis();
        // 1：事件仍存在，文件完好，较新
        String rel1 = store.relPathFor(1, "客厅", "d1", now);
        Path f1 = store.filePath(rel1);
        Files.createDirectories(f1.getParent());
        Files.write(f1, new byte[100]);
        store.put(new ClipStore.ClipRecord(1, "d1", rel1, ClipStore.STATUS_READY,
                now - 1000, now, 1000, 100, "", now - 1000, now));
        // 2：事件不存在 → 孤儿
        String rel2 = store.relPathFor(2, "客厅", "d1", now);
        Path f2 = store.filePath(rel2);
        Files.write(f2, new byte[100]);
        store.put(new ClipStore.ClipRecord(2, "d1", rel2, ClipStore.STATUS_READY,
                now - 1000, now, 1000, 100, "", now - 2000, now));
        // 3：事件存在但文件丢失 → 记录应清理
        String rel3 = store.relPathFor(3, "客厅", "d1", now);
        store.put(new ClipStore.ClipRecord(3, "d1", rel3, ClipStore.STATUS_READY,
                now - 1000, now, 1000, 100, "", now - 3000, now));

        int removed = store.collectGarbage(Set.of(1L, 3L), 0);
        assertTrue(removed >= 2);
        assertTrue(store.get(1).isPresent());
        assertTrue(store.get(2).isEmpty());
        assertTrue(store.get(3).isEmpty());
        assertFalse(Files.exists(f2));

        // 超配额：只保留总额 150 字节时，较新且唯一 100 字节的片段 1 仍在；
        // 再加一个 100 字节片段 4（更旧？不，更旧会先删）→ 总 200 > 150，删最旧
        String rel4 = store.relPathFor(4, "客厅", "d1", now);
        Path f4 = store.filePath(rel4);
        Files.write(f4, new byte[100]);
        store.put(new ClipStore.ClipRecord(4, "d1", rel4, ClipStore.STATUS_READY,
                now - 1000, now, 1000, 100, "", now - 5000, now - 5000));
        store.collectGarbage(Set.of(1L, 4L), 150);
        assertTrue(store.get(1).isPresent());
        assertTrue(store.get(4).isEmpty(), "超配额应淘汰较旧片段");
        assertTrue(Files.exists(f1));
    }

    @Test
    void customDirStoresNewClipsSeparatelyAndKeepsLegacyRelativeClips() throws Exception {
        Path custom = dir.resolve("custom-clips");
        java.util.concurrent.atomic.AtomicReference<String> setting =
                new java.util.concurrent.atomic.AtomicReference<>("");
        ClipStore store = new ClipStore(dir, setting::get);
        long now = System.currentTimeMillis();

        String legacyRel = store.relPathFor(1, "客厅", "d1", now);
        assertFalse(Path.of(legacyRel).isAbsolute(), "未配置目录时使用默认相对路径");
        Path legacyFile = store.filePath(legacyRel);
        assertTrue(legacyFile.startsWith(dir.resolve("events/clips")));

        setting.set(custom.toString());
        String customRel = store.relPathFor(2, "客厅", "d1", now);
        assertTrue(Path.of(customRel).isAbsolute(), "配置独立目录后应保存绝对路径");
        Path customFile = store.filePath(customRel);
        assertTrue(customFile.normalize().startsWith(custom.normalize()));
        Files.createDirectories(customFile.getParent());
        Files.write(customFile, new byte[]{1, 2, 3});
        store.put(new ClipStore.ClipRecord(2, "d1", customRel, ClipStore.STATUS_READY,
                now - 1000, now, 1000, 3, "", now - 1000, now));
        assertTrue(store.get(2).isPresent());
        assertTrue(Files.isRegularFile(customFile));
        assertTrue(store.tempDir().startsWith(custom));
        assertTrue(store.filePath(legacyRel).startsWith(dir.resolve("events/clips")),
                "历史相对路径片段仍指向默认目录");
        assertTrue(store.remove(2));
        assertFalse(Files.exists(customFile));
    }

    @Test
    void relPathUsesCameraNameAndDateDirectories() {
        ClipStore store = new ClipStore(dir);
        long ts = java.time.LocalDateTime.of(2026, 12, 29, 12, 0)
                .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        String rel = store.relPathFor(42, "门口/监控", "d2", ts);
        assertEquals("门口_监控/2026-12-29/42.mp4", rel);
        assertTrue(store.filePath(rel).startsWith(dir.resolve("events/clips/门口_监控/2026-12-29")));

        // 旧版按日期平铺的相对路径仍可解析（兼容历史片段）
        Path legacy = store.filePath("20261229/42.mp4");
        assertTrue(legacy.startsWith(dir.resolve("events/clips/20261229")));
        // 空设备名回落 did
        assertEquals("d9/2026-12-29/43.mp4", store.relPathFor(43, "", "d9", ts));
    }

    @Test
    void relPathRejectsTraversal() {
        ClipStore store = new ClipStore(dir);
        assertEquals(null, store.filePath("../evil.mp4"));
        assertEquals(null, store.filePath("../../etc/passwd"));
        List<Long> ids = List.of();
        assertTrue(ids.isEmpty());
    }
}
