package com.ainvr.record;

import com.ainvr.hub.StreamSink;
import com.ainvr.miss.MissCommands;
import com.ainvr.miss.MissPacket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.time.Clock;

/**
 * 录像消费者：订阅 StreamHub，把视频/音频写入 {@link Mp4SegmentRecorder} 的分段 MP4。
 *
 * <p>与 RTSP 等其他消费者共享同一条上游 CS2（单通道复用）。首个视频包到达时按实际编码
 * （H.265/H.264）懒初始化录像器；上游重连仅累计计数，时间轴连续性由录像器归一化处理。</p>
 */
public final class RecordingSink implements StreamSink, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RecordingSink.class);
    /** c302 等 2020 后机型 Opus 为 48kHz 双声道。 */
    private static final int OPUS_CHANNELS = 2;

    private final String did;
    private final File outDir;
    /** 摄像头名称；非空时写入 <outDir>/<摄像头名>/<日期>/ 分层目录。 */
    private final String cameraName;
    private final long segmentSeconds;

    private volatile Mp4SegmentRecorder recorder;
    private final Clock clock;
    private final long startedAt;
    private volatile long retryAt;
    private volatile long previousWriteMs;
    private long backoffMs = 2000;
    private boolean closed;
    /** 分段生命周期回调（透传给 {@link Mp4SegmentRecorder}，可为 null）。 */
    private final Mp4SegmentRecorder.SegmentListener segmentListener;
    private int currentGen;
    private int reconnects;
    private long videoPackets;
    private long videoBytes;
    private long audioPackets;
    /**
     * 前摇预录回灌后的去重窗口：实时订阅会回放当前 GOP（与预录尾部重叠），
     * 对首个 generation 中时间戳不大于预录最后时间戳的包直接跳过，避免重复帧。
     */
    private long skipUntilTs = Long.MIN_VALUE;
    private int skipGen = -1;
    private boolean skipPending;

    public RecordingSink(String did, File outDir, long segmentSeconds) {
        this(did, outDir, null, segmentSeconds, null);
    }

    public RecordingSink(String did, File outDir, String cameraName, long segmentSeconds) {
        this(did, outDir, cameraName, segmentSeconds, null);
    }

    /**
     * @param listener 分段开段/封段回调（可选）。由 {@code RecordingService} 传入以维护
     *                 录像分段内存索引；事件驱动比目录 mtime 轮询可靠（粗粒度文件系统上
     *                 mtime 可能延迟更新）。
     */
    public RecordingSink(String did, File outDir, long segmentSeconds,
                         Mp4SegmentRecorder.SegmentListener listener) {
        this(did, outDir, null, segmentSeconds, listener);
    }

    /**
     * 带摄像头名称的构造：录像写入 {@code <outDir>/<摄像头名>/<yyyy-MM-dd>/} 分层目录。
     */
    public RecordingSink(String did, File outDir, String cameraName, long segmentSeconds,
                         Mp4SegmentRecorder.SegmentListener listener) {
        this(did, outDir, cameraName, segmentSeconds, listener, Clock.systemUTC());
    }

    RecordingSink(String did, File outDir, String cameraName, long segmentSeconds,
                  Mp4SegmentRecorder.SegmentListener listener, Clock clock) {
        this.did = did;
        this.clock = clock;
        this.startedAt = clock.millis();
        this.outDir = outDir;
        this.cameraName = cameraName == null || cameraName.isBlank() ? null : cameraName.trim();
        this.segmentSeconds = segmentSeconds;
        this.segmentListener = listener;
    }

    @Override
    public void onReset(int generation) {
        currentGen = generation;
        if (skipPending && generation > 0) {
            // 首次订阅拿到真实 generation：之后的 GOP 回放按时间戳去重
            skipGen = generation;
            skipPending = false;
        } else if (skipGen >= 0 && generation != skipGen) {
            // 上游重连（新 generation）：时间戳可能重新起算，解除去重
            skipUntilTs = Long.MIN_VALUE;
            skipGen = -1;
        }
        if (generation > 1) {
            reconnects++;
            log.info("[{}] 录像感知上游重连（generation={}，累计 {} 次），分段时间轴自动续接",
                    did, generation, reconnects);
        }
    }

    /**
     * 前摇预录回灌：把运动触发前缓冲的历史包按原顺序喂给录像器，随后再订阅实时流。
     * 订阅时 CameraStream 会回放当前 GOP（与缓冲尾部重叠），{@link #onPacket} 会按
     * 时间戳跳过重复部分。首包必须是含参数集的 IDR，否则录像器会忽略直到下一个 IDR。
     */
    public void prime(java.util.List<MissPacket> packets) {
        if (packets == null || packets.isEmpty()) {
            return;
        }
        long minTs = Long.MAX_VALUE;
        long maxTs = Long.MIN_VALUE;
        for (MissPacket pkt : packets) {
            if (pkt == null || pkt.payload() == null || pkt.payload().length == 0) {
                continue;
            }
            if (pkt.isVideo() || pkt.codecId() == MissCommands.CODEC_OPUS) {
                minTs = Math.min(minTs, pkt.timestampMs());
                maxTs = Math.max(maxTs, pkt.timestampMs());
            }
        }
        long spanMs = (minTs != Long.MAX_VALUE && maxTs >= minTs) ? maxTs - minTs : 0L;
        int fed = 0;
        for (MissPacket packet : packets) {
            if (packet != null && packet.payload() != null && packet.payload().length > 0
                    && feed(packet, spanMs)) {
                fed++;
            }
        }
        if (fed > 0 && maxTs != Long.MIN_VALUE) {
            skipUntilTs = maxTs;
            skipPending = true;
        }
    }

    @Override
    public void onPacket(MissPacket pkt, int generation) {
        if (generation != currentGen) {
            return;
        }
        if (skipUntilTs != Long.MIN_VALUE && generation == skipGen
                && pkt.timestampMs() <= skipUntilTs) {
            return;
        }
        feed(pkt, 0);
    }

    private synchronized boolean feed(MissPacket packet, long preRollMs) {
        if (closed) return false;
        if (recorder != null && recorder.failed()) {
            previousWriteMs = Math.max(previousWriteMs, recorder.lastWriteMs());
            scheduleRetry();
            recorder.stop();
            recorder = null;
        }
        if (packet.isVideo()) {
            if (recorder == null) {
                if (clock.millis() < retryAt) return false;
                try {
                    var next = new Mp4SegmentRecorder(did, outDir, cameraName, segmentSeconds,
                            packet.isH265(), OPUS_CHANNELS, segmentListener);
                    next.setFirstSegmentBackdateMs(preRollMs);
                    next.start();
                    recorder = next;
                    retryAt = 0;
                } catch (IOException | RuntimeException | LinkageError failure) {
                    log.warn("[{}] 初始化录像器失败", did, failure);
                    scheduleRetry();
                    return false;
                }
            }
            if (recorder.lastWriteMs() > 0) backoffMs = 2000;
            recorder.feedVideo(packet.payload(), packet.timestampMs());
            videoPackets++;
            videoBytes += packet.payload().length;
            return true;
        }
        if (packet.codecId() == MissCommands.CODEC_OPUS && recorder != null) {
            recorder.feedAudio(packet.payload(), packet.timestampMs());
            audioPackets++;
            return true;
        }
        return false;
    }

    private void scheduleRetry() {
        retryAt = clock.millis() + backoffMs;
        log.warn("[{}] 录像异常，{} 秒后随视频流重试", did, backoffMs / 1000);
        backoffMs = Math.min(60000, backoffMs * 2);
    }

    public record Health(String state, long lastWriteMs, long retryAt) {
        public boolean healthy() {
            return state.equals("writing") || state.equals("starting");
        }
    }

    public Health health() {
        Mp4SegmentRecorder current = recorder;
        long lastWrite = current == null ? 0 : current.lastWriteMs();
        long nextAttempt = retryAt;
        String state;
        if (nextAttempt > 0 || (current != null && current.failed())) {
            state = "retrying";
        } else if (clock.millis() - Math.max(startedAt, lastWrite) > 60_000) {
            state = "stalled";
        } else {
            state = lastWrite == 0 ? "starting" : "writing";
        }
        return new Health(state, Math.max(previousWriteMs, lastWrite), nextAttempt);
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (recorder != null) {
            recorder.stop();
        }
    }

    public int reconnects() {
        return reconnects;
    }

    public long videoPackets() {
        return videoPackets;
    }

    public long videoBytes() {
        return videoBytes;
    }

    public long audioPackets() {
        return audioPackets;
    }

    public long segmentCount() {
        Mp4SegmentRecorder current = recorder;
        return current == null ? 0 : current.segmentCount();
    }

    /** 当前正在写入的分段文件名；未开始/已封段/已停止时为 null。 */
    public String currentSegmentName() {
        Mp4SegmentRecorder current = recorder;
        return current == null ? null : current.currentSegmentName();
    }
}
