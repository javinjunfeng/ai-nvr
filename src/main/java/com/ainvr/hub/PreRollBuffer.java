package com.ainvr.hub;

import com.ainvr.miss.MissCommands;
import com.ainvr.miss.MissPacket;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 单路摄像头的滚动预录缓冲：保留最近若干秒（以关键帧为起点）的视频/Opus 包，
 * 供运动自动录像触发时回灌给录像器，实现事件前 10~15 秒前摇。
 *
 * <p>只保存 {@link MissPacket} 引用（负载不复制）；窗口按整 GOP 裁剪，回灌起点必为
 * IDR；另设字节硬上限兜底，避免长 GOP / 高码率把堆撑爆。{@code offer} 在
 * {@link CameraStream} 的 {@code deliverLock} 内调用，{@code snapshot} 由触发录像的
 * 线程调用，方法均用 synchronized 保护。</p>
 */
public final class PreRollBuffer {

    /** 默认单路内存上限：15s 1080p H.265 约 4~8MB，24MB 足以覆盖高码率并兜底异常。 */
    public static final long DEFAULT_MAX_BYTES = 24L * 1024 * 1024;
    /** 时间戳大幅回退（未收到 reset 的异常）判定阈值。 */
    private static final long BACKWARD_TS_TOLERANCE_MS = 2_000L;

    private record Entry(MissPacket packet, boolean key, int bytes) {
    }

    private final Deque<Entry> entries = new ArrayDeque<>();
    private final long maxBytes;
    private long bytes;
    private long windowMs;
    private long latestTs = Long.MIN_VALUE;
    private int generation = -1;

    public PreRollBuffer() {
        this(DEFAULT_MAX_BYTES);
    }

    public PreRollBuffer(long maxBytes) {
        this.maxBytes = Math.max(1L, maxBytes);
    }

    /** 设置预录窗口（毫秒）；0 表示关闭并立即释放缓冲。 */
    public synchronized void setWindowMs(long ms) {
        this.windowMs = Math.max(0L, ms);
        if (windowMs == 0) {
            clearLocked();
        } else {
            trim();
        }
    }

    public synchronized long windowMs() {
        return windowMs;
    }

    /** 上游重连（新 generation）：清空旧连接残留包。 */
    public synchronized void reset(int gen) {
        clearLocked();
        generation = gen;
    }

    /**
     * 喂入一个媒体包。只保留视频包与 Opus 音频包（与录像器封装口径一致）。
     *
     * @param gen      当前连接代数
     * @param pkt      媒体包
     * @param keyframe 视频包是否为 IDR 关键帧（音频传 false）
     */
    public synchronized void offer(int gen, MissPacket pkt, boolean keyframe) {
        if (windowMs <= 0 || pkt == null || pkt.payload() == null || pkt.payload().length == 0) {
            return;
        }
        if (gen != generation) {
            clearLocked();
            generation = gen;
        }
        boolean video = pkt.isVideo();
        boolean opus = pkt.codecId() == MissCommands.CODEC_OPUS;
        if (!video && !opus) {
            return;
        }
        if (latestTs != Long.MIN_VALUE
                && pkt.timestampMs() + BACKWARD_TS_TOLERANCE_MS < latestTs) {
            clearLocked();
        }
        Entry e = new Entry(pkt, video && keyframe, pkt.payload().length);
        entries.addLast(e);
        bytes += e.bytes;
        if (pkt.timestampMs() > latestTs) {
            latestTs = pkt.timestampMs();
        }
        trim();
    }

    /** 当前可回灌的包快照（从最早的关键帧开始）；缓冲为空或尚无关键帧时返回空列表。 */
    public synchronized List<MissPacket> snapshot() {
        if (windowMs <= 0 || entries.isEmpty()) {
            return List.of();
        }
        Entry first = entries.peekFirst();
        if (first == null || !first.key) {
            return List.of();
        }
        List<MissPacket> out = new ArrayList<>(entries.size());
        for (Entry e : entries) {
            out.add(e.packet);
        }
        return out;
    }

    /** 当前缓冲的包数（诊断/测试用）。 */
    public synchronized int size() {
        return entries.size();
    }

    /** 当前缓冲占用的负载字节数（诊断/测试用）。 */
    public synchronized long bufferedBytes() {
        return bytes;
    }

    private void clearLocked() {
        entries.clear();
        bytes = 0;
        latestTs = Long.MIN_VALUE;
    }

    private void trim() {
        // 1) 去掉首个关键帧之前的不可解码前缀
        Entry firstKey = null;
        for (Entry e : entries) {
            if (e.key) {
                firstKey = e;
                break;
            }
        }
        if (firstKey == null) {
            trimByBytes();
            return;
        }
        while (entries.peekFirst() != firstKey) {
            bytes -= entries.pollFirst().bytes;
        }
        // 2) 时间窗口：第二个关键帧已早于窗口下界时，丢弃整个第一个 GOP
        long cutoff = latestTs - windowMs;
        while (true) {
            Entry secondKey = secondKey();
            if (secondKey == null || secondKey.packet.timestampMs() > cutoff) {
                break;
            }
            dropUntil(secondKey);
        }
        trimByBytes();
    }

    private void trimByBytes() {
        while (bytes > maxBytes && !entries.isEmpty()) {
            Entry secondKey = secondKey();
            if (secondKey == null) {
                // 单个 GOP 仍超限：整段丢弃，等下一个关键帧重新开始
                clearLocked();
                return;
            }
            dropUntil(secondKey);
        }
    }

    /** 队列中第二个关键帧（第一个 GOP 之后的下一个起点）；不存在返回 null。 */
    private Entry secondKey() {
        boolean seenFirst = false;
        for (Entry e : entries) {
            if (e.key) {
                if (!seenFirst) {
                    seenFirst = true;
                } else {
                    return e;
                }
            }
        }
        return null;
    }

    private void dropUntil(Entry stop) {
        while (!entries.isEmpty() && entries.peekFirst() != stop) {
            bytes -= entries.pollFirst().bytes;
        }
    }
}
