package com.ainvr.web.service;

import com.ainvr.store.EventStore;
import com.ainvr.web.api.ApiException;
import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVIOContext;
import org.bytedeco.ffmpeg.avformat.AVStream;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC;
import static org.bytedeco.ffmpeg.global.avcodec.AV_PKT_FLAG_KEY;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_free;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_unref;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_parameters_copy;
import static org.bytedeco.ffmpeg.global.avformat.AVIO_FLAG_WRITE;
import static org.bytedeco.ffmpeg.global.avformat.av_interleaved_write_frame;
import static org.bytedeco.ffmpeg.global.avformat.av_read_frame;
import static org.bytedeco.ffmpeg.global.avformat.av_write_trailer;
import static org.bytedeco.ffmpeg.global.avformat.avformat_alloc_output_context2;
import static org.bytedeco.ffmpeg.global.avformat.avformat_close_input;
import static org.bytedeco.ffmpeg.global.avformat.avformat_find_stream_info;
import static org.bytedeco.ffmpeg.global.avformat.avformat_free_context;
import static org.bytedeco.ffmpeg.global.avformat.avformat_new_stream;
import static org.bytedeco.ffmpeg.global.avformat.avformat_open_input;
import static org.bytedeco.ffmpeg.global.avformat.avformat_write_header;
import static org.bytedeco.ffmpeg.global.avformat.avio_closep;
import static org.bytedeco.ffmpeg.global.avformat.avio_open;
import static org.bytedeco.ffmpeg.global.avutil.AVMEDIA_TYPE_AUDIO;
import static org.bytedeco.ffmpeg.global.avutil.AVMEDIA_TYPE_VIDEO;
import static org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR;
import static org.bytedeco.ffmpeg.global.avutil.AV_NOPTS_VALUE;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_free;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_set;
import static org.bytedeco.ffmpeg.global.avutil.av_log_set_level;

/**
 * 连续视频导出：把同一摄像头多个 fMP4 分段流拷贝合并为一个连续 MP4。
 *
 * <p>项目按 2 分钟切分 fMP4（CMAF），直接打包多段仍是多个文件；本服务用进程内 FFmpeg
 * （libavformat/libavcodec，JavaCPP）按时间顺序读取所有重叠分段，重写 PTS/DTS 为一条连续
 * 时间线并输出普通 MP4（faststart），H.265 视频流重贴 {@code hvc1} 标签以兼容 iPhone/Safari。</p>
 *
 * <p>支持自定义时间范围与事件告警导出：范围首段按关键帧裁剪、末段按目标时间截止；
 * 未重编码（stream copy），导出速度接近磁盘拷贝速度。分段间若原本存在空档（移动侦测录像），
 * 导出结果按顺序首尾相接，不插入黑场。</p>
 */
@Service
public class VideoExportService {

    private static final Logger log = LoggerFactory.getLogger(VideoExportService.class);

    /** 单次导出的最大时间范围（24 小时），避免误选超大区间拖垮内存/磁盘。 */
    public static final long MAX_RANGE_MS = 24L * 3600 * 1000;
    /** 单次导出最多合并的分段数。 */
    public static final int MAX_SEGMENTS = 2000;
    /** 事件导出默认前后窗口（秒）。 */
    public static final int DEFAULT_EVENT_PRE_SEC = 5;
    public static final int DEFAULT_EVENT_POST_SEC = 30;
    private static final int MAX_EVENT_PRE_SEC = 600;
    private static final int MAX_EVENT_POST_SEC = 3600;
    /** 临时导出目录（位于录像根目录下，不参与录像索引/清理统计）。 */
    private static final String EXPORT_TMP_DIR = ".ainvr-export";
    private static final long EXPORT_TTL_MS = 6L * 3600 * 1000;
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 导出的单个分段引用（来自录像索引，durMs 为估算时长）。 */
    public record ExportSegment(String name, long startMs, long durMs, long size, boolean recording) {
    }

    /** 导出计划：clippedStartMs/clippedEndMs 为实际匹配到的录像覆盖范围。 */
    public record ExportPlan(String did, long startMs, long endMs, long clippedStartMs, long clippedEndMs,
                             List<ExportSegment> segments, long estimatedBytes) {
    }

    private final RecordingService recordings;
    private final EventStore events;

    public VideoExportService(RecordingService recordings, EventStore events) {
        this.recordings = recordings;
        this.events = events;
    }

    /** 自定义时间范围导出计划。 */
    public ExportPlan planRange(String did, long startMs, long endMs) {
        return planInternal(did, startMs, endMs);
    }

    /** 事件告警导出计划：以事件时间为中心，前 preSec 秒到后 postSec 秒。 */
    public ExportPlan planEvent(long eventId, int preSec, int postSec) {
        EventStore.AlarmEvent event = events.find(eventId)
                .orElseThrow(() -> ApiException.notFound("事件不存在：id=" + eventId));
        if (preSec < 0 || preSec > MAX_EVENT_PRE_SEC) {
            throw ApiException.badRequest("preSec 必须在 0.." + MAX_EVENT_PRE_SEC + " 秒之间");
        }
        if (postSec < 1 || postSec > MAX_EVENT_POST_SEC) {
            throw ApiException.badRequest("postSec 必须在 1.." + MAX_EVENT_POST_SEC + " 秒之间");
        }
        long center = event.createdAt();
        long start = center - preSec * 1000L;
        long end = center + postSec * 1000L;
        return planInternal(event.did(), start, end);
    }

    private ExportPlan planInternal(String did, long startMs, long endMs) {
        if (did == null || did.isBlank()) {
            throw ApiException.badRequest("缺少设备 DID");
        }
        if (endMs <= startMs) {
            throw ApiException.badRequest("结束时间必须晚于开始时间");
        }
        if (endMs - startMs > MAX_RANGE_MS) {
            throw ApiException.badRequest("单次导出时间范围不能超过 24 小时，请缩小范围");
        }
        List<RecordingService.SegmentSpan> spans;
        try {
            spans = recordings.segmentsInRange(did, startMs, endMs);
        } catch (IOException e) {
            throw new ApiException(500, "读取录像索引失败：" + e.getMessage());
        }
        if (spans.isEmpty()) {
            throw ApiException.notFound("该时间范围内没有找到录像（" + did + "）");
        }
        if (spans.size() > MAX_SEGMENTS) {
            throw ApiException.badRequest("该时间范围内分段数量过多（" + spans.size() + " 段，上限 "
                    + MAX_SEGMENTS + "），请缩小时间范围");
        }
        List<ExportSegment> segs = new ArrayList<>(spans.size());
        long estimatedBytes = 0;
        long clippedStart = Math.max(startMs, spans.get(0).startMs());
        long clippedEnd = Math.min(endMs, spans.get(spans.size() - 1).startMs() + spans.get(spans.size() - 1).durMs());
        for (RecordingService.SegmentSpan s : spans) {
            segs.add(new ExportSegment(s.name(), s.startMs(), s.durMs(), s.size(), s.recording()));
            estimatedBytes += Math.max(0, s.size());
        }
        if (clippedEnd <= clippedStart) {
            throw ApiException.notFound("该时间范围内没有可用的录像片段");
        }
        return new ExportPlan(did, startMs, endMs, clippedStart, clippedEnd, segs, estimatedBytes);
    }

    /**
     * 生成合并后的连续 MP4 临时文件。调用方负责在下载完成后删除。
     *
     * @throws IOException 合并失败（无有效视频/FFmpeg 错误）
     */
    public File createExportFile(ExportPlan plan) throws IOException {
        File dir = new File(recordings.rootDir(), EXPORT_TMP_DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建导出临时目录：" + dir.getAbsolutePath());
        }
        cleanupOld(dir);
        String safeDid = plan.did().replaceAll("[^A-Za-z0-9._-]", "_");
        String name = "export-" + safeDid + "-" + LocalDateTime.now().format(FILE_TIME)
                + "-" + Long.toHexString(System.nanoTime()) + ".mp4";
        File out = new File(dir, name);
        try {
            new Merger(plan).run(out);
        } catch (IOException e) {
            try { Files.deleteIfExists(out.toPath()); } catch (IOException ignore) { }
            throw e;
        }
        if (!out.isFile() || out.length() == 0) {
            try { Files.deleteIfExists(out.toPath()); } catch (IOException ignore) { }
            throw new IOException("导出失败：未生成有效视频文件");
        }
        return out;
    }

    /** 清理遗留的导出临时文件（下载中断/进程重启等）。 */
    private void cleanupOld(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        long cutoff = System.currentTimeMillis() - EXPORT_TTL_MS;
        for (File f : files) {
            if (f.isFile() && f.getName().startsWith("export-") && f.lastModified() < cutoff) {
                try { Files.deleteIfExists(f.toPath()); } catch (IOException ignore) { }
            }
        }
    }

    /** 删除单个导出临时文件（供控制器流式发送完/异常时调用）。 */
    public void deleteQuietly(File file) {
        if (file != null) {
            try { Files.deleteIfExists(file.toPath()); } catch (IOException ignore) { }
        }
    }

    // ==================== FFmpeg 合并实现 ====================

    /** 时间基（避免直接持有 FFmpeg 可变 AVRational 指针）。 */
    private record Tb(int num, int den) {
        static Tb of(AVRational r) {
            return new Tb(Math.max(1, r.num()), Math.max(1, r.den()));
        }
        long toUs(long ts) {
            return Math.round((double) ts * num / den * 1_000_000.0);
        }
        long fromUs(long us) {
            return Math.round((double) us * den / (num * 1_000_000.0));
        }
    }

    private record OutStream(int index, int type, long codecId, Tb tb) {
    }

    private final class Merger {
        private final ExportPlan plan;

        Merger(ExportPlan plan) {
            this.plan = plan;
        }

        void run(File outFile) throws IOException {
            av_log_set_level(AV_LOG_ERROR);
            AVFormatContext outCtx = null;
            AVIOContext outPb = null;
            boolean headerWritten = false;
            AVPacket pkt = av_packet_alloc();
            try {
                List<OutStream> outStreams = null;
                long outOffsetUs = 0;
                int writtenSegments = 0;
                int writtenPackets = 0;
                for (ExportSegment seg : plan.segments()) {
                    File segFile = locateSegment(seg.name());
                    if (segFile == null) {
                        log.warn("导出跳过不存在的录像分段：{}", seg.name());
                        continue;
                    }
                    AVFormatContext in = openInput(segFile);
                    if (in == null) {
                        log.warn("导出跳过无法打开的录像分段：{}", seg.name());
                        continue;
                    }
                    try {
                        if (outCtx == null) {
                            outCtx = new AVFormatContext(null);
                            int rc = avformat_alloc_output_context2(outCtx, null, "mp4", outFile.getAbsolutePath());
                            if (rc < 0) {
                                throw new IOException("创建 MP4 输出上下文失败 rc=" + rc);
                            }
                            outStreams = new ArrayList<>();
                            for (int i = 0; i < in.nb_streams(); i++) {
                                AVStream is = in.streams(i);
                                int type = is.codecpar().codec_type();
                                if (type != AVMEDIA_TYPE_VIDEO && type != AVMEDIA_TYPE_AUDIO) {
                                    continue;
                                }
                                AVStream os = avformat_new_stream(outCtx, (AVCodec) null);
                                if (os == null) {
                                    throw new IOException("创建输出流失败");
                                }
                                avcodec_parameters_copy(os.codecpar(), is.codecpar());
                                os.time_base(is.time_base());
                                long codecId = is.codecpar().codec_id();
                                if (type == AVMEDIA_TYPE_VIDEO) {
                                    if (codecId == AV_CODEC_ID_HEVC) {
                                        // iPhone/Safari 只认 hvc1（参数集在样本条目内）；旧段可能是 hev1。
                                        os.codecpar().codec_tag(mktag('h', 'v', 'c', '1'));
                                    } else if (codecId == AV_CODEC_ID_H264) {
                                        os.codecpar().codec_tag(mktag('a', 'v', 'c', '1'));
                                    }
                                }
                                outStreams.add(new OutStream(os.index(), type, codecId, Tb.of(is.time_base())));
                            }
                            boolean hasVideo = false;
                            for (OutStream os : outStreams) {
                                if (os.type() == AVMEDIA_TYPE_VIDEO) {
                                    hasVideo = true;
                                    break;
                                }
                            }
                            if (!hasVideo) {
                                throw new IOException("分段中未找到视频流");
                            }
                            outPb = new AVIOContext(null);
                            if (avio_open(outPb, outFile.getAbsolutePath(), AVIO_FLAG_WRITE) < 0) {
                                throw new IOException("无法创建输出文件：" + outFile.getAbsolutePath());
                            }
                            outCtx.pb(outPb);
                            AVDictionary opts = new AVDictionary();
                            av_dict_set(opts, "movflags", "faststart", 0);
                            int wh = avformat_write_header(outCtx, opts);
                            av_dict_free(opts);
                            if (wh < 0) {
                                throw new IOException("写 MP4 头失败 rc=" + wh);
                            }
                            headerWritten = true;
                        }

                        SegmentResult r = processSegment(in, seg, outCtx, outStreams, outOffsetUs, pkt);
                        if (r.packets > 0) {
                            writtenSegments++;
                            writtenPackets += r.packets;
                            outOffsetUs += Math.max(1_000L, r.durationUs);
                        }
                    } catch (IOException e) {
                        throw e;
                    } catch (RuntimeException e) {
                        log.warn("导出处理分段异常 {}：{}", seg.name(), e.toString());
                    } finally {
                        try { avformat_close_input(in); } catch (Throwable ignore) { }
                    }
                }
                if (outCtx == null || !headerWritten || writtenSegments == 0 || writtenPackets == 0) {
                    throw new IOException("所选时间范围内没有可解码的录像内容");
                }
                int trc = av_write_trailer(outCtx);
                if (trc < 0) {
                    log.warn("导出写 trailer 返回 rc={}", trc);
                }
                log.info("连续视频导出完成：did={} 分段={} 包={} 输出={}B",
                        plan.did(), writtenSegments, writtenPackets, outFile.length());
            } finally {
                if (pkt != null) {
                    try { av_packet_free(pkt); } catch (Throwable ignore) { }
                }
                if (outCtx != null) {
                    try {
                        if (outPb != null && outCtx.pb() != null) {
                            avio_closep(outPb);
                            outCtx.pb((AVIOContext) null);
                        }
                    } catch (Throwable ignore) { }
                    try { avformat_free_context(outCtx); } catch (Throwable ignore) { }
                }
            }
        }

        private File locateSegment(String name) {
            // ExportPlan 只保存名称；录像根目录由 RecordingService 唯一持有。
            // 走 resolveFile 做路径穿越校验，文件不存在/已被清理时跳过该段。
            try {
                return recordings.resolveFile(name);
            } catch (RuntimeException e) {
                return null;
            }
        }

        private AVFormatContext openInput(File file) {
            AVFormatContext in = new AVFormatContext(null);
            int rc = avformat_open_input(in, file.getAbsolutePath(), null, null);
            if (rc < 0) {
                try { avformat_free_context(in); } catch (Throwable ignore) { }
                return null;
            }
            rc = avformat_find_stream_info(in, (org.bytedeco.javacpp.PointerPointer) null);
            if (rc < 0) {
                // 当前正在写入的未封段可能暂时读不到 stream info：关闭后跳过
                try { avformat_close_input(in); } catch (Throwable ignore) { }
                return null;
            }
            return in;
        }

        private SegmentResult processSegment(AVFormatContext in, ExportSegment seg, AVFormatContext outCtx,
                                             List<OutStream> outStreams, long outOffsetUs, AVPacket pkt) throws IOException {
            int[] map = new int[in.nb_streams()];
            Tb[] inTbs = new Tb[in.nb_streams()];
            for (int i = 0; i < in.nb_streams(); i++) {
                map[i] = -1;
                AVStream is = in.streams(i);
                int type = is.codecpar().codec_type();
                long codecId = is.codecpar().codec_id();
                for (OutStream os : outStreams) {
                    if (os.type() == type && os.codecId() == codecId) {
                        map[i] = os.index();
                        inTbs[i] = Tb.of(is.time_base());
                        break;
                    }
                }
            }
            long trimStartUs = Math.max(0L, (plan.startMs() - seg.startMs()) * 1000L);
            long trimEndUs = Math.min(seg.durMs(), plan.endMs() - seg.startMs()) * 1000L;
            if (trimEndUs <= trimStartUs) {
                return new SegmentResult(0, 0);
            }

            boolean started = false;
            boolean ended = false;
            long keptStartUs = 0;
            long lastVideoRelUs = -1;
            long prevVideoRelUs = -1;
            long videoFrameDurUs = 40_000L;
            long maxVideoRelUs = -1;
            long maxAudioRelUs = -1;
            int packets = 0;

            while (!ended) {
                int rc = av_read_frame(in, pkt);
                if (rc < 0) {
                    break; // EOF 或读错误
                }
                try {
                    int inIdx = pkt.stream_index();
                    int outIdx = (inIdx >= 0 && inIdx < map.length) ? map[inIdx] : -1;
                    if (outIdx < 0) {
                        continue;
                    }
                    Tb inTb = inTbs[inIdx];
                    long ptsRaw = pkt.pts() == AV_NOPTS_VALUE ? pkt.dts() : pkt.pts();
                    long dtsRaw = pkt.dts() == AV_NOPTS_VALUE ? ptsRaw : pkt.dts();
                    if (ptsRaw == AV_NOPTS_VALUE || dtsRaw == AV_NOPTS_VALUE) {
                        continue;
                    }
                    long ptsUs = inTb.toUs(ptsRaw);
                    long dtsUs = inTb.toUs(dtsRaw);
                    boolean isVideo = outStreams.get(outIdx).type() == AVMEDIA_TYPE_VIDEO;
                    boolean isKey = (pkt.flags() & AV_PKT_FLAG_KEY) != 0;

                    if (!started) {
                        if (!isVideo || !isKey) {
                            continue;
                        }
                        if (ptsUs < trimStartUs) {
                            continue;
                        }
                        if (ptsUs >= trimEndUs) {
                            ended = true;
                            continue;
                        }
                        started = true;
                        keptStartUs = ptsUs;
                        // 首个保留帧相对输出起点为 0；写入逻辑见下方 writePacket
                    }

                    long relPtsUs = ptsUs - keptStartUs;
                    long relDtsUs = dtsUs - keptStartUs;
                    if (isVideo) {
                        if (ptsUs >= trimEndUs) {
                            ended = true;
                            continue;
                        }
                        if (relPtsUs < 0) {
                            continue;
                        }
                        if (lastVideoRelUs >= 0) {
                            long delta = relPtsUs - lastVideoRelUs;
                            if (delta > 0 && delta <= 500_000L) {
                                videoFrameDurUs = delta;
                            }
                        }
                        prevVideoRelUs = lastVideoRelUs;
                        lastVideoRelUs = relPtsUs;
                        if (relPtsUs > maxVideoRelUs) {
                            maxVideoRelUs = relPtsUs;
                        }
                        writePacket(pkt, outCtx, outStreams.get(outIdx), inTb, outOffsetUs,
                                relPtsUs, Math.max(0, relDtsUs));
                        packets++;
                    } else {
                        if (ptsUs >= trimEndUs) {
                            continue;
                        }
                        if (relPtsUs < 0) {
                            continue;
                        }
                        if (relPtsUs > maxAudioRelUs) {
                            maxAudioRelUs = relPtsUs;
                        }
                        writePacket(pkt, outCtx, outStreams.get(outIdx), inTb, outOffsetUs,
                                relPtsUs, Math.max(0, relDtsUs));
                        packets++;
                    }
                } finally {
                    av_packet_unref(pkt);
                }
            }

            if (!started || packets == 0) {
                return new SegmentResult(0, 0);
            }
            long durationUs = Math.max(1_000L, Math.max(maxVideoRelUs + videoFrameDurUs, maxAudioRelUs + 20_000L));
            return new SegmentResult(packets, durationUs);
        }

        private void writePacket(AVPacket pkt, AVFormatContext outCtx, OutStream os, Tb inTb,
                                 long outOffsetUs, long relPtsUs, long relDtsUs) throws IOException {
            long outPtsUs = outOffsetUs + relPtsUs;
            long outDtsUs = outOffsetUs + relDtsUs;
            if (outDtsUs > outPtsUs) {
                outDtsUs = outPtsUs;
            }
            if (outDtsUs < 0) {
                outDtsUs = 0;
            }
            if (outPtsUs < outDtsUs) {
                outPtsUs = outDtsUs;
            }
            pkt.pts(os.tb().fromUs(outPtsUs));
            pkt.dts(os.tb().fromUs(outDtsUs));
            if (pkt.duration() > 0) {
                pkt.duration(os.tb().fromUs(Math.max(1L, inTb.toUs(pkt.duration()))));
            }
            pkt.stream_index(os.index());
            int wr = av_interleaved_write_frame(outCtx, pkt);
            if (wr < 0) {
                throw new IOException("写导出视频包失败 rc=" + wr);
            }
        }
    }

    /** FFmpeg MKTAG 语义：a | b<<8 | c<<16 | d<<24（小端 fourcc）。 */
    private static int mktag(char a, char b, char c, char d) {
        return a | (b << 8) | (c << 16) | (d << 24);
    }

    private record SegmentResult(int packets, long durationUs) {
    }
}
