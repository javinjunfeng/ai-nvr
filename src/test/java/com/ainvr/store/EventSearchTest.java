package com.ainvr.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 事件检索 Filter：关键词、多类型、时间区间、有快照与排序。 */
class EventSearchTest {

    @TempDir
    Path dir;

    @Test
    void keywordMatchesTitleDeviceTypeAndDetections() {
        EventStore store = new EventStore(dir);
        store.add("d1", "客厅", "motion", "info", "检测到画面变化", 0.2, new byte[]{1, 2}, List.of());
        store.add("d2", "门口", "person", "warning", "检测到画面变化", 0.9, null,
                List.of(Map.of("label", "person", "score", 0.87)));
        store.add("d1", "客厅", "offline", "warn", "设备离线", 0, null, List.of());

        assertEquals(2, store.filter(EventStore.Filter.search(
                null, null, null, null, null, null, null, "客厅", null, null, 20, 0)).size());
        assertEquals(2, store.filter(EventStore.Filter.search(
                null, null, null, null, null, null, null, "画面变化", null, null, 20, 0)).size());
        assertEquals(1, store.filter(EventStore.Filter.search(
                null, null, null, null, null, null, null, "person", null, null, 20, 0)).size());
        assertEquals(0, store.filter(EventStore.Filter.search(
                null, null, null, null, null, null, null, "不存在 关键词", null, null, 20, 0)).size());
    }

    @Test
    void typesTimeRangeSnapshotAndSortingWork() {
        EventStore store = new EventStore(dir);
        store.add("d1", "客厅", "motion", "info", "a", 0.2, new byte[]{1}, List.of());
        store.add("d1", "客厅", "person", "warning", "b", 0.9, null, List.of());
        store.add("d2", "门口", "vehicle", "warning", "c", 0.5, new byte[]{1}, List.of());

        assertEquals(2, store.filter(EventStore.Filter.search(
                null, null, List.of("motion", "person"), null,
                null, null, null, null, null, "time_desc", 20, 0)).size());
        assertEquals(2, store.filter(EventStore.Filter.search(
                null, null, null, null, null, null, null, null, true, "time_desc", 20, 0)).size());
        assertEquals(0, store.filter(EventStore.Filter.search(
                null, null, null, null, null, 1L, 2L, null, null, "time_desc", 20, 0)).size());

        List<EventStore.AlarmEvent> asc = store.filter(EventStore.Filter.search(
                null, null, null, null, null, null, null, null, null, "time_asc", 20, 0));
        assertEquals(1, asc.get(0).id());
        List<EventStore.AlarmEvent> byScore = store.filter(EventStore.Filter.search(
                null, null, null, null, null, null, null, null, null, "score_desc", 20, 0));
        assertEquals(0.9, byScore.get(0).score());
    }

    @Test
    void listPaginationStillWorksWithNewFilter() {
        EventStore store = new EventStore(dir);
        for (int i = 0; i < 5; i++) {
            store.add("d1", "客厅", "motion", "info", "e" + i, 0.2, null, List.of());
        }
        EventStore.Page page = store.list(EventStore.Filter.search(
                null, null, null, null, null, null, null, "客厅", null, "time_desc", 2, 1));
        assertEquals(5, page.total());
        assertEquals(2, page.items().size());
        assertEquals(4, page.items().get(0).id());
        assertTrue(page.items().get(1).id() < page.items().get(0).id());
    }
}
