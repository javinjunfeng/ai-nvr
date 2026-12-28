package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.web.config.NvrProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 录像分段范围查询（连续导出底层依赖）：跨天、排序、时长估算与范围过滤。
 */
class RecordingServiceSegmentsRangeTest {

    @TempDir
    Path dir;

    private static final class TestService extends RecordingService {
        TestService(NvrProperties props, AppSettingsStore settings) {
            super(props, null, null, null, settings);
        }

        @Override
        protected Set<String> writingSegments() {
            return Collections.emptySet();
        }
    }

    @Test
    void segmentsInRangeListsOrderedOverlappingSpans() throws Exception {
        NvrProperties props = new NvrProperties();
        props.setRecordingDir(dir.toString());
        RecordingService svc = new TestService(props, mock(AppSettingsStore.class));

        LocalDateTime t1 = LocalDateTime.of(2026, 12, 28, 12, 0, 0);
        LocalDateTime t2 = t1.plusSeconds(120);
        LocalDateTime t3 = t1.plusSeconds(240);
        // 第二天的另一段（用于验证跨天查询）
        LocalDateTime t4 = LocalDateTime.of(2026, 12, 29, 0, 1, 0);
        createSegment("rec-d1-001-20261228-120000.mp4", t1);
        createSegment("rec-d1-002-20261228-120200.mp4", t2);
        createSegment("rec-d1-003-20261229-000100.mp4", t4);
        createSegment("rec-d2-001-20261228-120000.mp4", t1);

        long ms1 = t1.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long ms2 = t2.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long ms4 = t4.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();

        List<RecordingService.SegmentSpan> one = svc.segmentsInRange("d1", ms1 + 1000, ms1 + 5000);
        assertEquals(1, one.size());
        assertEquals("rec-d1-001-20261228-120000.mp4", one.get(0).name());
        assertTrue(one.get(0).durMs() >= 119_000);

        List<RecordingService.SegmentSpan> two = svc.segmentsInRange("d1", ms1 + 1000, ms2 + 5000);
        assertEquals(2, two.size());
        assertEquals(ms1, two.get(0).startMs());
        assertEquals(ms2, two.get(1).startMs());

        List<RecordingService.SegmentSpan> crossDay = svc.segmentsInRange("d1", ms1, ms4 + 1000);
        assertEquals(3, crossDay.size());
        assertEquals(ms4, crossDay.get(2).startMs());
    }

    private void createSegment(String name, LocalDateTime start) throws Exception {
        Path f = dir.resolve(name);
        Files.writeString(f, "dummy");
        long ms = start.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        Files.setLastModifiedTime(f, FileTime.fromMillis(ms + 120_000));
    }
}
