package com.ainvr.web.service;

/** 16 kHz PCM 的轻量 VAD 辅助类，供后续 whisper.cpp 分段器复用。 */
public final class VoiceActivityDetector {
    private VoiceActivityDetector() {}

    /** 使用短时 RMS 判断是否存在语音活动，阈值单位为归一化振幅。 */
    public static boolean hasVoice(short[] pcm16k, double threshold) {
        if (pcm16k == null || pcm16k.length == 0) return false;
        double sum = 0;
        for (short sample : pcm16k) {
            double value = sample / 32768.0;
            sum += value * value;
        }
        double rms = Math.sqrt(sum / pcm16k.length);
        return rms >= Math.max(0.001, Math.min(1.0, threshold));
    }
}
