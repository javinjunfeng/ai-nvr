package com.ainvr.hub;

import com.ainvr.miss.MissCommands;
import com.ainvr.miss.MissPacket;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 滚动预录缓冲：关键帧对齐、时间窗裁剪、字节上限与连接代数重置。 */
class PreRollBufferTest {

    private static MissPacket video(long ts, boolean key, int bytes) {
        byte[] payload = new byte[bytes];
        payload[0] = (byte) (key ? 1 : 0);
        return new MissPacket(MissCommands.CODEC_H265, 0, 0, ts, payload);
    }

    private static MissPacket audio(long ts) {
        return new MissPacket(MissCommands.CODEC_OPUS, 0, 0, ts, new byte[16]);
    }

    @Test
    void disabledWindowBuffersNothing() {
        PreRollBuffer b = new PreRollBuffer();
        b.offer(1, video(1000, true, 10), true);
        assertTrue(b.snapshot().isEmpty());
        assertEquals(0, b.size());
    }

    @Test
    void snapshotStartsAtEarliestKeyframeInsideWindow() {
        PreRollBuffer b = new PreRollBuffer();
        b.setWindowMs(8_000);
        // GOP1: 0s 起；GOP2: 5s 起；GOP3: 12s 起；最新 14s，窗口下界 = 6s
        b.offer(1, video(0, true, 10), true);
        b.offer(1, audio(100), false);
        b.offer(1, video(1000, false, 10), false);
        b.offer(1, video(5000, true, 10), true);
        b.offer(1, audio(5100), false);
        b.offer(1, video(6000, false, 10), false);
        b.offer(1, video(12000, true, 10), true);
        b.offer(1, video(14000, false, 10), false);
        List<MissPacket> snap = b.snapshot();
        // GOP2(5s) 的起点 5s <= 6s 故 GOP1 被整段丢弃；从 GOP2 开始，包含音频
        assertEquals(5, snap.size());
        assertEquals(5000, snap.get(0).timestampMs());
        assertEquals(14000, snap.get(snap.size() - 1).timestampMs());
    }

    @Test
    void keepsSingleLongGopEvenWhenOlderThanWindow() {
        PreRollBuffer b = new PreRollBuffer();
        b.setWindowMs(5_000);
        b.offer(1, video(0, true, 10), true);
        b.offer(1, video(1000, false, 10), false);
        b.offer(1, video(4000, false, 10), false);
        List<MissPacket> snap = b.snapshot();
        assertEquals(3, snap.size(), "单 GOP 超过窗口时保留整个 GOP，保证有关键帧可回灌");
        assertEquals(0, snap.get(0).timestampMs());
    }

    @Test
    void maxBytesDropsOldestWholeGop() {
        PreRollBuffer b = new PreRollBuffer(25);
        b.setWindowMs(60_000);
        b.offer(1, video(0, true, 10), true);
        b.offer(1, video(1000, false, 10), false);
        b.offer(1, video(2000, true, 10), true);
        b.offer(1, video(3000, false, 10), false);
        b.offer(1, video(4000, true, 10), true);
        List<MissPacket> snap = b.snapshot();
        assertTrue(b.bufferedBytes() <= 25);
        assertEquals(4000, snap.get(0).timestampMs(), "超出字节上限应整 GOP 丢弃最旧段");
    }

    @Test
    void resetAndBackwardTimestampClearBuffer() {
        PreRollBuffer b = new PreRollBuffer();
        b.setWindowMs(10_000);
        b.offer(1, video(0, true, 10), true);
        assertEquals(1, b.size());
        b.offer(2, video(1000, true, 10), true);
        assertEquals(1, b.size(), "generation 变化应清空旧连接缓冲");

        b.offer(2, video(200_000, true, 10), true);
        b.offer(2, video(1_000, false, 10), false);
        assertEquals(1, b.size(), "时间戳大幅回退应清空重新累积");
    }

    @Test
    void ignoresNonOpusAudioAndBlankPayload() {
        PreRollBuffer b = new PreRollBuffer();
        b.setWindowMs(10_000);
        b.offer(1, new MissPacket(MissCommands.CODEC_PCMA, 0, 0, 100, new byte[8]), false);
        b.offer(1, new MissPacket(MissCommands.CODEC_H265, 0, 0, 200, new byte[0]), true);
        assertEquals(0, b.size());
    }
}
