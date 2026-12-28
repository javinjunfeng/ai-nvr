package com.ainvr.web.service;

import com.ainvr.store.EventStore;
import com.ainvr.web.api.ApiException;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_free;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_unref;
import static org.bytedeco.ffmpeg.global.avformat.av_read_frame;
import static org.bytedeco.ffmpeg.global.avformat.avformat_close_input;
import static org.bytedeco.ffmpeg.global.avformat.avformat_find_stream_info;
import static org.bytedeco.ffmpeg.global.avformat.avformat_open_input;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 连续视频导出：范围/事件计划校验、分段筛选与 FFmpeg 流拷贝合并端到端验证。
 */
class VideoExportServiceTest {

    @TempDir
    Path dir;

    private RecordingService recordings;
    private EventStore events;
    private VideoExportService service;

    @BeforeEach
    void setUp() {
        recordings = mock(RecordingService.class);
        events = new EventStore(dir.resolve("data"));
        service = new VideoExportService(recordings, events);
        when(recordings.rootDir()).thenReturn(dir.toFile());
    }

    @AfterEach
    void tearDown() {
        // 清理导出产生的临时文件目录
        Path tmp = dir.resolve(".ainvr-export");
        if (Files.isDirectory(tmp)) {
            try (var s = Files.list(tmp)) {
                s.forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignore) { } });
            } catch (IOException ignore) { }
        }
    }

    @Test
    void planRangeRejectsInvalidRangesAndEmptyResults() throws Exception {
        ApiException bad = assertThrows(ApiException.class, () -> service.planRange("d1", 2000, 1000));
        assertEquals(400, bad.getStatus());

        ApiException tooLong = assertThrows(ApiException.class,
                () -> service.planRange("d1", 0, VideoExportService.MAX_RANGE_MS + 1));
        assertEquals(400, tooLong.getStatus());

        when(recordings.segmentsInRange("d1", 1000, 5000)).thenReturn(List.of());
        ApiException missing = assertThrows(ApiException.class, () -> service.planRange("d1", 1000, 5000));
        assertEquals(404, missing.getStatus());
    }

    @Test
    void planRangeBuildsClippedPlanAndRejectsTooManySegments() throws Exception {
        File f1 = dir.resolve("rec-d1-001-20261228-120000.mp4").toFile();
        File f2 = dir.resolve("rec-d1-002-20261228-120200.mp4").toFile();
        long start = 1_700_000_000_000L;
        when(recordings.segmentsInRange("d1", start + 1000, start + 130_000)).thenReturn(List.of(
                new RecordingService.SegmentSpan("rec-d1-001-20261228-120000.mp4", f1, start, 120_000, false, 1000),
                new RecordingService.SegmentSpan("rec-d1-002-20261228-120200.mp4", f2, start + 120_000, 120_000, true, 2000)));
        VideoExportService.ExportPlan plan = service.planRange("d1", start + 1000, start + 130_000);
        assertEquals("d1", plan.did());
        assertEquals(2, plan.segments().size());
        assertEquals(start + 1000, plan.clippedStartMs());
        assertEquals(start + 130_000, plan.clippedEndMs());
        assertEquals(3000, plan.estimatedBytes());
        assertTrue(plan.segments().get(1).recording());

        List<RecordingService.SegmentSpan> many = new ArrayList<>();
        for (int i = 0; i < VideoExportService.MAX_SEGMENTS + 1; i++) {
            many.add(new RecordingService.SegmentSpan("s" + i + ".mp4", f1, start + i * 1000L, 1000, false, 1));
        }
        when(recordings.segmentsInRange("d1", start, start + 100_000)).thenReturn(many);
        ApiException ex = assertThrows(ApiException.class, () -> service.planRange("d1", start, start + 100_000));
        assertEquals(400, ex.getStatus());
    }

    @Test
    void planEventUsesEventCenterAndValidatesBounds() throws Exception {
        EventStore.AlarmEvent ev = events.add("d1", "客厅", "motion", "info", "motion", 0.3, null, List.of());
        long center = ev.createdAt();
        when(recordings.segmentsInRange(eq("d1"), anyLong(), anyLong())).thenReturn(List.of(
                new RecordingService.SegmentSpan("seg.mp4", dir.resolve("seg.mp4").toFile(),
                        center - 10_000, 60_000, false, 100)));

        VideoExportService.ExportPlan plan = service.planEvent(ev.id(), 5, 30);
        assertEquals(center - 5_000, plan.startMs());
        assertEquals(center + 30_000, plan.endMs());
        assertEquals("d1", plan.did());

        assertEquals(404, assertThrows(ApiException.class, () -> service.planEvent(99999, 5, 30)).getStatus());
        assertEquals(400, assertThrows(ApiException.class, () -> service.planEvent(ev.id(), -1, 30)).getStatus());
        assertEquals(400, assertThrows(ApiException.class, () -> service.planEvent(ev.id(), 5, 0)).getStatus());
    }

    @Test
    void mergeTwoSegmentsIntoSingleContinuousPlayableMp4() throws Exception {
        File seg1 = copyResource("/export/seg1.mp4", "seg1.mp4");
        File seg2 = copyResource("/export/seg2.mp4", "seg2.mp4");
        when(recordings.resolveFile("seg1.mp4")).thenReturn(seg1);
        when(recordings.resolveFile("seg2.mp4")).thenReturn(seg2);
        long base = 1_700_000_000_000L;
        VideoExportService.ExportPlan plan = new VideoExportService.ExportPlan(
                "d1", base, base + 4042, base, base + 4042,
                List.of(
                        new VideoExportService.ExportSegment("seg1.mp4", base, 2021, seg1.length(), false),
                        new VideoExportService.ExportSegment("seg2.mp4", base + 2021, 2021, seg2.length(), false)),
                seg1.length() + seg2.length());

        File out = service.createExportFile(plan);
        assertTrue(out.isFile(), "应生成导出文件");
        assertTrue(out.length() > 10_000, "导出文件应包含实际视频数据");
        try (Probe p = probe(out)) {
            assertEquals(2, p.streams, "应保留视频+音频两条流");
            assertTrue(p.packets > 50, "应包含两个分段的全部媒体包");
            assertTrue(p.durationSec > 3.5 && p.durationSec < 4.6,
                    "两段 2s 分段应合并为约 4s 的连续视频，实际 " + p.durationSec);
        }
    }

    @Test
    void trimStartAndEndProducesShorterSingleFile() throws Exception {
        File seg1 = copyResource("/export/seg1.mp4", "seg1.mp4");
        File seg2 = copyResource("/export/seg2.mp4", "seg2.mp4");
        when(recordings.resolveFile("seg1.mp4")).thenReturn(seg1);
        when(recordings.resolveFile("seg2.mp4")).thenReturn(seg2);
        long base = 1_700_000_000_000L;
        // 从第一段 1.0s 处开始，到第二段 1.0s 处结束 → 约 2s
        VideoExportService.ExportPlan plan = new VideoExportService.ExportPlan(
                "d1", base + 1000, base + 3021, base + 1000, base + 3021,
                List.of(
                        new VideoExportService.ExportSegment("seg1.mp4", base, 2021, seg1.length(), false),
                        new VideoExportService.ExportSegment("seg2.mp4", base + 2021, 2021, seg2.length(), false)),
                seg1.length() + seg2.length());

        File out = service.createExportFile(plan);
        assertTrue(out.isFile());
        try (Probe p = probe(out)) {
            assertEquals(2, p.streams);
            assertTrue(p.packets > 20);
            assertTrue(p.durationSec > 1.5 && p.durationSec < 2.7,
                    "裁剪后应约 2s，实际 " + p.durationSec);
        }
    }

    @Test
    void mergeFailsWhenSegmentsContainNoUsableMedia() throws Exception {
        File junk = dir.resolve("junk.mp4").toFile();
        Files.writeString(junk.toPath(), "not a video");
        when(recordings.resolveFile("junk.mp4")).thenReturn(junk);
        VideoExportService.ExportPlan plan = new VideoExportService.ExportPlan(
                "d1", 0, 10_000, 0, 10_000,
                List.of(new VideoExportService.ExportSegment("junk.mp4", 0, 10_000, 9, false)), 9);
        assertThrows(IOException.class, () -> service.createExportFile(plan));
        assertFalse(new File(dir.toFile(), ".ainvr-export/junk.mp4").exists());
    }

    private File copyResource(String resource, String name) throws IOException {
        Path target = dir.resolve(name);
        try (InputStream in = VideoExportServiceTest.class.getResourceAsStream(resource)) {
            assertNotNull(in, "缺少测试资源 " + resource);
            Files.copy(in, target);
        }
        return target.toFile();
    }

    private static final class Probe implements AutoCloseable {
        int streams;
        int packets;
        double durationSec;
        private AVFormatContext ctx;

        @Override
        public void close() {
            if (ctx != null) {
                avformat_close_input(ctx);
                ctx = null;
            }
        }
    }

    private static Probe probe(File file) throws IOException {
        Probe p = new Probe();
        AVFormatContext in = new AVFormatContext(null);
        int rc = avformat_open_input(in, file.getAbsolutePath(), null, null);
        if (rc < 0) {
            throw new IOException("avformat_open_input rc=" + rc);
        }
        p.ctx = in;
        avformat_find_stream_info(in, (org.bytedeco.javacpp.PointerPointer) null);
        p.streams = in.nb_streams();
        AVPacket pkt = av_packet_alloc();
        try {
            long lastPts = 0;
            while (av_read_frame(in, pkt) >= 0) {
                p.packets++;
                if (pkt.pts() != org.bytedeco.ffmpeg.global.avutil.AV_NOPTS_VALUE) {
                    // 用流时间基换算为秒，仅用于宽泛断言
                    int idx = pkt.stream_index();
                    var tb = in.streams(idx).time_base();
                    double sec = pkt.pts() * (double) tb.num() / tb.den();
                    if (sec > lastPts) {
                        lastPts = (long) Math.ceil(sec);
                    }
                }
                av_packet_unref(pkt);
            }
            p.durationSec = in.duration() > 0 ? in.duration() / 1_000_000.0 : lastPts;
        } finally {
            av_packet_free(pkt);
        }
        return p;
    }
}
