package com.ainvr.web.api;

import com.ainvr.store.EventStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 事件 API 的 HTTP 层：筛选/分页、统计、标记处理、删除、快照字节与 404。 */
class EventsWebTest {

    private static final byte[] JPEG = "FAKE-JPEG".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dir;

    private EventStore store;
    private com.ainvr.store.ClipStore clipStore;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        store = new EventStore(dir);
        clipStore = new com.ainvr.store.ClipStore(dir);
        mvc = MockMvcBuilders.standaloneSetup(new EventsController(store,
                        new com.ainvr.web.service.SnapshotArchiveService(new com.ainvr.store.AppSettingsStore(dir), store),
                        clipStore))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void listSupportsFilteringAndNewestFirst() throws Exception {
        store.add("d1", "客厅", "motion", "info", "a", 0.2, JPEG, List.of());
        store.add("d2", "门口", "motion", "info", "b", 0.3, null, List.of());
        store.add("d1", "客厅", "person", "warning", "c", 0.9, null, List.of());

        mvc.perform(get("/api/events"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.list[0].id").value(3))
                .andExpect(jsonPath("$.list[0].typeName").value("AI 人形检测"));

        mvc.perform(get("/api/events").param("did", "d1").param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.list.length()").value(1));
    }

    @Test
    void presenceFiltersExposeNamesAndSeparateCounts() throws Exception {
        store.add("d1", "客厅", "stationary", "info", "静止", 0.8, JPEG, List.of());
        store.add("d1", "客厅", "loitering", "warning", "滞留", 0.9, JPEG, List.of());
        store.add("d1", "客厅", "person", "info", "人形", 0.8, JPEG, List.of());
        mvc.perform(get("/api/events").param("types", "stationary,loitering"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.list[0].typeName").value("长时间滞留"))
                .andExpect(jsonPath("$.list[1].typeName").value("静止人员"))
                .andExpect(jsonPath("$.facets.byType.stationary").value(1))
                .andExpect(jsonPath("$.facets.byType.loitering").value(1));
    }

    @Test
    void statsReflectsHandledState() throws Exception {
        store.add("d1", "客厅", "motion", "info", "a", 0.2, null, List.of());
        store.add("d1", "客厅", "motion", "info", "b", 0.3, null, List.of());
        mvc.perform(get("/api/events/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.unhandled").value(2));

        mvc.perform(put("/api/events/1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"handled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handled").value(true));
        mvc.perform(get("/api/events/stats"))
                .andExpect(jsonPath("$.unhandled").value(1));
    }

    @Test
    void snapshotServesJpegWithNoStoreAndMissingReturns404() throws Exception {
        store.add("d1", "客厅", "motion", "info", "a", 0.2, JPEG, List.of());
        store.add("d1", "客厅", "motion", "info", "b", 0.3, null, List.of());

        mvc.perform(get("/api/events/1/snapshot"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_JPEG))
                .andExpect(header().string("Cache-Control", "no-store, no-cache, must-revalidate"))
                .andExpect(content().bytes(JPEG));
        mvc.perform(get("/api/events/2/snapshot")).andExpect(status().isNotFound());
        mvc.perform(get("/api/events/99/snapshot")).andExpect(status().isNotFound());
    }

    @Test
    void searchSupportsKeywordTypesClipFilterAndFacets() throws Exception {
        store.add("d1", "客厅", "motion", "info", "检测到画面变化", 0.2, JPEG, List.of());
        store.add("d2", "门口", "person", "warning", "检测到画面变化", 0.9, null, List.of());
        store.add("d2", "门口", "offline", "warn", "设备离线", 0, null, List.of());
        long now = System.currentTimeMillis();
        String rel = clipStore.relPathFor(1, "客厅", "d1", now);
        clipStore.put(new com.ainvr.store.ClipStore.ClipRecord(1, "d1", rel,
                com.ainvr.store.ClipStore.STATUS_READY, now - 45_000, now, 45_000, 1234,
                "", now, now));

        mvc.perform(get("/api/events").param("q", "门口"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.facets.byDid.d2").value(2));
        mvc.perform(get("/api/events").param("types", "motion,person"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.facets.byType.motion").value(1))
                .andExpect(jsonPath("$.facets.byType.person").value(1));
        mvc.perform(get("/api/events").param("hasClip", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.list[0].id").value(1))
                .andExpect(jsonPath("$.list[0].clipStatus").value("READY"))
                .andExpect(jsonPath("$.list[0].clipUrl").value("/api/events/1/clip"))
                .andExpect(jsonPath("$.facets.withClip").value(1));
        mvc.perform(get("/api/events").param("sort", "time_asc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list[0].id").value(1));
    }

    @Test
    void identityActivityOnlyCountsRetainedKnownIdentitiesOncePerEvent() throws Exception {
        var event = store.add("front", "前门", "person", "info", "多人", 0.9, null, List.of(
                Map.of("identityId", "id1", "identityName", "爸爸", "identityKind", "person", "known", true),
                Map.of("identityId", "id1", "identityName", "旧名", "identityKind", "person", "known", true),
                Map.of("identityId", " ", "identityName", "空编号", "known", true),
                Map.of("identityId", "id2", "identityName", "陌生人", "known", false)));
        mvc.perform(get("/api/events/identity-activity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].identityId").value("id1"))
                .andExpect(jsonPath("$.items[0].identityName").value("爸爸"))
                .andExpect(jsonPath("$.items[0].kind").value("person"))
                .andExpect(jsonPath("$.items[0].eventCount").value(1));
        store.delete(event.id());
        mvc.perform(get("/api/events/identity-activity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void identityActivityUsesLocalDayAndLatestCameraRegardlessOfEventOrder() throws Exception {
        ZoneId zone = ZoneId.systemDefault();
        long midnight = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli();
        Map<String, Object> cat = Map.of("identityId", "cat", "identityName", "咪咪",
                "identityKind", "cat", "known", true);
        Map<String, Object> person = Map.of("identityId", "id1", "identityName", "爸爸",
                "identityKind", "person", "known", true);
        EventStore history = mock(EventStore.class);
        when(history.eventsWithDetections()).thenReturn(List.of(
                new EventStore.AlarmEvent(1, "d2", "客厅", "pet", "info", "今天", 0.9, "", midnight,
                        true, midnight, List.of(cat), 3),
                new EventStore.AlarmEvent(2, "d1", "前门", "person", "info", "昨天", 0.8, "", midnight - 1,
                        false, null, List.of(cat, person), 0)));
        MockMvc historyMvc = MockMvcBuilders.standaloneSetup(new EventsController(history, null, clipStore)).build();
        historyMvc.perform(get("/api/events/identity-activity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].identityId").value("cat"))
                .andExpect(jsonPath("$.items[0].lastSeenMs").value(midnight))
                .andExpect(jsonPath("$.items[0].deviceName").value("客厅"))
                .andExpect(jsonPath("$.items[0].did").value("d2"))
                .andExpect(jsonPath("$.items[0].todayCount").value(1))
                .andExpect(jsonPath("$.items[0].eventCount").value(2))
                .andExpect(jsonPath("$.items[1].identityId").value("id1"))
                .andExpect(jsonPath("$.items[1].todayCount").value(0))
                .andExpect(jsonPath("$.items[1].eventCount").value(1));
    }

    @Test
    void identityFilterFacetsAndClear() throws Exception {
        List<java.util.Map<String, Object>> withDad = List.of(java.util.Map.of(
                "type", "person", "label", "face", "score", 0.9,
                "identityId", "id-dad", "identityName", "爸爸",
                "identityKind", "person", "known", true, "identityScore", 0.88));
        List<java.util.Map<String, Object>> withCat = List.of(java.util.Map.of(
                "type", "pet", "label", "cat", "score", 0.8,
                "identityId", "", "identityName", "未知猫",
                "identityKind", "cat", "known", false, "identityScore", 0.31));
        store.add("d1", "客厅", "person", "info", "识别到 爸爸", 0.9, JPEG, withDad);
        store.add("d1", "客厅", "pet", "info", "检测到宠物", 0.8, JPEG, withCat);

        mvc.perform(get("/api/events").param("identity", "爸爸"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.list[0].identityNames[0]").value("爸爸"))
                .andExpect(jsonPath("$.list[0].identities[0].id").value("id-dad"))
                .andExpect(jsonPath("$.facets.byIdentity.爸爸").value(1));
        mvc.perform(get("/api/events").param("identity", "id-dad"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/events").param("identity", "未知猫"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.list[0].type").value("pet"));

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/events/clear")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirm\":\"CLEAR\",\"identity\":\"未知猫\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(1))
                .andExpect(jsonPath("$.remaining").value(1));
    }

    @Test
    void deleteAndUnknownIdsReturn404() throws Exception {
        store.add("d1", "客厅", "motion", "info", "a", 0.2, null, List.of());
        mvc.perform(delete("/api/events/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(1));
        mvc.perform(delete("/api/events/1")).andExpect(status().isNotFound());
        mvc.perform(put("/api/events/1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"handled\":true}")).andExpect(status().isNotFound());
    }
}
