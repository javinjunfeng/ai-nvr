package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.ClipSettings;
import com.ainvr.store.ClipStore;
import com.ainvr.store.EventStore;
import com.ainvr.web.api.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;

/** 事件独立成片任务：成功生成、等待尾段、无录像失败与按需请求。 */
class EventClipServiceTest {

    private static final long NOW = 1_700_000_000_000L;

    @TempDir
    Path dir;

    private EventStore events;
    private ClipStore clips;
    private RecordingService recordings;
    private VideoExportService exportService;
    private AppSettingsStore settings;
    private EventClipService service;
    private long eventId;

    @BeforeEach
    void setUp() throws Exception {
        events = new EventStore(dir);
        clips = new ClipStore(dir);
        recordings = Mockito.mock(RecordingService.class);
        exportService = Mockito.mock(VideoExportService.class);
        settings = new AppSettingsStore(dir);
        // 功能默认关闭；单测显式开启后再验证生成流程
        settings.saveClipSettings(new ClipSettings(true, true, 15, 30, 2048));
        Clock clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
        service = new EventClipService(events, clips, recordings, exportService, settings, clock);
        eventId = events.add("d1", "客厅", "motion", "info", "检测到画面变化", 0.5, null, List.of()).id();
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    void generatesReadyClipFromRecordedSegments() throws Exception {
        long start = NOW - 45_000;
        long end = NOW - 1_000;
        String rel = clips.relPathFor(eventId, "客厅", "d1", NOW);
        clips.put(new ClipStore.ClipRecord(eventId, "d1", rel, ClipStore.STATUS_QUEUED,
                start, end, 0, 0, "", NOW - 50_000, NOW - 40_000));
        Mockito.when(exportService.planRange("d1", start, end)).thenReturn(new VideoExportService.ExportPlan(
                "d1", start, end, start + 1000, end,
                List.of(new VideoExportService.ExportSegment("rec-d1-001-20261228-120000.mp4",
                        start, 40_000, 1000, false)), 1000));
        Mockito.when(exportService.createExportFile(any())).thenAnswer(inv -> {
            File f = dir.resolve("export-tmp.mp4").toFile();
            Files.write(f.toPath(), new byte[]{1, 2, 3, 4, 5});
            return f;
        });

        Object[] r = service.process(eventId);

        assertFalse((Boolean) r[0], "覆盖完成后应结束任务");
        ClipStore.ClipRecord rec = clips.get(eventId).orElseThrow();
        assertEquals(ClipStore.STATUS_READY, rec.status());
        assertEquals(43_000, rec.durationMs());
        assertEquals(5, rec.size());
        assertEquals("", rec.error());
        Path file = clips.filePath(rec.file());
        assertTrue(Files.isRegularFile(file));
        assertEquals(5, Files.size(file));
    }

    @Test
    void waitsWhenTargetEndIsInFuture() {
        long start = NOW - 10_000;
        long end = NOW + 10_000;
        String rel = clips.relPathFor(eventId, "客厅", "d1", NOW);
        clips.put(new ClipStore.ClipRecord(eventId, "d1", rel, ClipStore.STATUS_QUEUED,
                start, end, 0, 0, "", NOW - 20_000, NOW - 10_000));

        Object[] r = service.process(eventId);

        assertTrue((Boolean) r[0], "目标结束时间未到应重试");
        assertTrue((Long) r[1] > 0);
        assertEquals(ClipStore.STATUS_GENERATING, clips.get(eventId).orElseThrow().status());
        Mockito.verify(exportService, Mockito.never()).planRange(any(), Mockito.anyLong(), Mockito.anyLong());
    }

    @Test
    void failsWithNoRecordingWhenNothingMatchesAfterDeadline() {
        long start = NOW - 200_000;
        long end = NOW - 150_000;
        String rel = clips.relPathFor(eventId, "客厅", "d1", NOW);
        clips.put(new ClipStore.ClipRecord(eventId, "d1", rel, ClipStore.STATUS_QUEUED,
                start, end, 0, 0, "", NOW - 210_000, NOW - 200_000));
        Mockito.when(exportService.planRange("d1", start, end))
                .thenThrow(ApiException.notFound("该时间范围内没有找到录像"));

        Object[] r = service.process(eventId);

        assertFalse((Boolean) r[0]);
        ClipStore.ClipRecord rec = clips.get(eventId).orElseThrow();
        assertEquals(ClipStore.STATUS_FAILED, rec.status());
        assertTrue(rec.error().contains("NO_RECORDING"));
    }

    @Test
    void requestClipQueuesTaskAndReturnsStatus() {
        Map<String, Object> st = service.requestClip(eventId, 5, 120, true);
        assertEquals("QUEUED", st.get("status"));
        assertTrue(clips.get(eventId).isPresent());
    }

    @Test
    void presenceClipsOnlyQueueWhenRecordingIsAvailable() {
        settings.saveMotion(new com.ainvr.store.MotionSettings(true, 0.12, 2, 30, 2, 8,
                30, 2000, List.of(), true, 20));
        service.start();
        var stationary = events.add("d1", "客厅", "stationary", "info", "静止", 0.9, null, List.of());
        assertTrue(clips.get(stationary.id()).isEmpty());
        Mockito.when(recordings.isRecording("d1")).thenReturn(true);
        var loitering = events.add("d1", "客厅", "loitering", "warning", "滞留", 0.9, null, List.of());
        assertTrue(clips.get(loitering.id()).isPresent());
        assertEquals("QUEUED", service.requestClip(stationary.id(), 5, 15, false).get("status"));
        Mockito.verify(recordings, Mockito.never()).start(Mockito.anyString(), any());
    }

    @Test
    void disabledSettingSkipsAutoEnqueueAndRejectsManualRequest() {
        settings.saveClipSettings(new ClipSettings(false, true, 15, 30, 2048));
        service.onEventChanged(events.find(eventId).orElseThrow());
        assertTrue(clips.get(eventId).isEmpty(), "默认关闭时不应自动成片");

        ApiException ex = org.junit.jupiter.api.Assertions.assertThrows(ApiException.class,
                () -> service.requestClip(eventId, null, null, false));
        assertEquals(400, ex.getStatus());
        assertTrue(ex.getMessage().contains("已关闭"));
    }
}
