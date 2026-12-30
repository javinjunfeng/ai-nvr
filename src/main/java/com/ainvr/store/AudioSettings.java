package com.ainvr.store;

/** 音频事件与字幕分析设置。默认关闭，避免启用后额外占用摄像头音频订阅和 CPU。 */
public record AudioSettings(
        boolean enabled,
        boolean babyCryEnabled,
        boolean catMeowEnabled,
        boolean asrEnabled,
        double threshold,
        int cooldownSec,
        int retentionDays,
        String language,
        String modelPath,
        int cpuThreads) {

    public static final AudioSettings DEFAULTS = new AudioSettings(
            false, true, true, false, 0.75, 45, 30, "auto", "", 2);

    public AudioSettings {
        threshold = clamp(threshold, 0.5, 0.99);
        cooldownSec = (int) clamp(cooldownSec, 10, 3600);
        retentionDays = (int) clamp(retentionDays, 0, 3650);
        language = language == null || language.isBlank() ? "auto" : language.trim();
        modelPath = modelPath == null ? "" : modelPath.trim();
        cpuThreads = (int) clamp(cpuThreads, 1, 32);
    }

    private static double clamp(double value, double min, double max) {
        if (Double.isNaN(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}
