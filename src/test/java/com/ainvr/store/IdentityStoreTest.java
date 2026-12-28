package com.ainvr.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 身份库：样本保存、余弦匹配（阈值/间隔）、删除与重启恢复。 */
class IdentityStoreTest {

    @TempDir
    Path dir;

    @Test
    void createAddSampleMatchAndPersist() {
        IdentityStore store = new IdentityStore(dir);
        IdentityStore.Identity a = store.create("爸爸", "person");
        IdentityStore.Identity b = store.create("妈妈", "person");
        assertEquals("person", a.kind());
        assertTrue(a.enabled());

        // 爸爸样本向量 [1,0,0]，妈妈样本向量 [0,1,0]
        var sa = store.addSample(a.id(), new float[]{2, 0, 0}, new byte[]{1, 2, 3}, "upload").orElseThrow();
        store.addSample(b.id(), new float[]{0, 1, 0}, new byte[]{4, 5, 6}, "upload");
        assertEquals(1, store.get(a.id()).orElseThrow().samples().size());
        assertNotNull(store.sampleThumb(a.id(), sa.id()));

        // 近似爸爸向量命中爸爸
        IdentityStore.MatchResult m = store.match(new float[]{1, 0.1f, 0}, 0.55, 0.05);
        assertTrue(m.known());
        assertEquals("爸爸", m.name());
        assertTrue(m.score() > 0.9);

        // 与两个身份都接近且间隔不足 → 未知
        IdentityStore.MatchResult ambiguous = store.match(new float[]{1, 0.95f, 0}, 0.4, 0.20);
        assertFalse(ambiguous.known());

        // 与任何样本都不相似 → 未知
        IdentityStore.MatchResult unknown = store.match(new float[]{0, 0, 1}, 0.55, 0.05);
        assertFalse(unknown.known());

        // 重启恢复
        IdentityStore reloaded = new IdentityStore(dir);
        assertEquals(2, reloaded.list().size());
        assertEquals(1, reloaded.get(a.id()).orElseThrow().samples().size());
        assertTrue(reloaded.match(new float[]{1, 0, 0}, 0.55, 0.05).known());
    }

    @Test
    void updateDisableDeleteAndRemoveSample() throws Exception {
        IdentityStore store = new IdentityStore(dir);
        IdentityStore.Identity id = store.create("宝宝", "person");
        var s = store.addSample(id.id(), new float[]{1, 0}, new byte[]{9, 9}, "event#1").orElseThrow();
        Path thumb = dir.resolve("identities/thumbs").resolve(s.thumb());
        assertTrue(Files.isRegularFile(thumb));

        // 停用后不参与匹配
        store.update(id.id(), null, false, null);
        assertFalse(store.match(new float[]{1, 0}, 0.3, 0).known());
        store.update(id.id(), "宝宝改名", true, 0.6);
        assertEquals("宝宝改名", store.get(id.id()).orElseThrow().name());
        assertEquals(0.6, store.get(id.id()).orElseThrow().threshold());

        assertTrue(store.removeSample(id.id(), s.id()));
        assertFalse(Files.exists(thumb));
        assertTrue(store.get(id.id()).orElseThrow().samples().isEmpty());

        store.addSample(id.id(), new float[]{1, 0}, new byte[]{7}, "upload");
        assertTrue(store.delete(id.id()));
        assertTrue(store.get(id.id()).isEmpty());
        assertEquals(0, new IdentityStore(dir).list().size());
    }

    @Test
    void matchFiltersByKindAndCatKindAccepted() {
        IdentityStore store = new IdentityStore(dir);
        IdentityStore.Identity person = store.create("爸爸", "person");
        IdentityStore.Identity cat = store.create("咪咪", "pet");
        assertEquals("cat", cat.kind());
        store.addSample(person.id(), new float[]{1, 0}, new byte[]{1}, "upload");
        store.addSample(cat.id(), new float[]{1, 0}, new byte[]{2}, "upload");
        assertTrue(store.hasKind("cat"));
        assertTrue(store.hasKind("person"));

        IdentityStore.MatchResult mp = store.match(new float[]{1, 0}, 0.5, 0, "person");
        assertTrue(mp.known());
        assertEquals("爸爸", mp.name());
        IdentityStore.MatchResult mc = store.match(new float[]{1, 0}, 0.5, 0, "cat");
        assertTrue(mc.known());
        assertEquals("咪咪", mc.name());
        assertFalse(store.match(new float[]{1, 0}, 0.5, 0, "other").known());

        boolean thrown = false;
        try {
            store.create("非法", "robot");
        } catch (IllegalArgumentException e) {
            thrown = true;
        }
        assertTrue(thrown);
    }

    @Test
    void emptyNameRejected() {
        IdentityStore store = new IdentityStore(dir);
        boolean thrown = false;
        try {
            store.create("  ", "person");
        } catch (IllegalArgumentException e) {
            thrown = true;
        }
        assertTrue(thrown);
        assertEquals(List.of(), store.list());
    }
}
