package com.ainvr.record;

import com.ainvr.store.DirNames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** v2.5.5 录像目录布局：摄像头名/日期 分目录与历史分段序号续接。 */
class RecordingLayoutPathTest {

    @TempDir
    Path dir;

    @Test
    void dirNamesSanitizesCameraNameAndFormatsDate() {
        assertEquals("客厅监控", DirNames.device("客厅监控", "d1"));
        assertEquals("cam_1", DirNames.device("cam/1", "d1"));
        assertEquals("d9", DirNames.device("  ", "d9"));
        assertEquals("unknown", DirNames.device(null, null));
        assertEquals("2026-12-29", DirNames.date(LocalDateTime.of(2026, 12, 29, 8, 30)));
    }

    @Test
    void recorderScansExistingSegmentsUnderCameraDateFolders() throws Exception {
        Path day = dir.resolve("客厅监控").resolve("2026-12-29");
        Path prevDay = dir.resolve("客厅监控").resolve("2026-12-28");
        Files.createDirectories(day);
        Files.createDirectories(prevDay);
        Files.write(day.resolve("rec-d1-005-20261229-120000.mp4"), new byte[]{1, 2});
        Files.write(prevDay.resolve("rec-d1-009-20261228-230000.mp4"), new byte[]{1, 2});
        Mp4SegmentRecorder rec = new Mp4SegmentRecorder("d1", dir.toFile(), "客厅监控", 60, false, 1);
        assertEquals(9, rec.segmentCount(), "应按摄像头目录跨日期扫描最大分段序号");
    }

    @Test
    void legacyFlatConstructorStillScansOutDir() throws Exception {
        Files.createDirectories(dir.resolve("flat").resolve("unused"));
        Path flat = dir.resolve("flat");
        Files.write(flat.resolve("rec-d2-007-20261229-120000.mp4"), new byte[]{1, 2});
        Mp4SegmentRecorder rec = new Mp4SegmentRecorder("d2", flat.toFile(), 60, false, 1);
        assertEquals(7, rec.segmentCount());
    }
}
