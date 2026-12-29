package com.ainvr.store;

/**
 * 事件独立成片配置（settings.json 的 {@code clip} 子对象）。
 *
 * <p>成片指事件时刻前后若干秒的独立 MP4，供事件页直接播放/下载；自动成片依赖已有录像分段
 * （持续录像或运动触发自动录像 + 前摇预录）。功能默认关闭，需在设置页开启；
 * 参数在每轮生成任务执行前重新读取。</p>
 *
 * <p>v2.5.1 新增 {@code dir}：独立成片存储目录（绝对路径），留空使用数据目录下
 * {@code events/clips}；仅影响之后生成的片段，历史片段仍按原路径访问。</p>
 */
public record ClipSettings(boolean enabled, boolean auto, int preSec, int postSec,
                           int maxTotalMB, String dir) {

    public static final ClipSettings DEFAULTS = new ClipSettings(false, true, 15, 30, 2048, "");

    /** 兼容旧 5 参数构造（未指定独立存储目录）。 */
    public ClipSettings(boolean enabled, boolean auto, int preSec, int postSec, int maxTotalMB) {
        this(enabled, auto, preSec, postSec, maxTotalMB, "");
    }

    public ClipSettings {
        preSec = (int) clamp(preSec, 0, 60);
        postSec = (int) clamp(postSec, 5, 120);
        maxTotalMB = (int) clamp(maxTotalMB, 100, 102400);
        dir = dir == null ? "" : dir.trim();
    }

    public long preMs() {
        return preSec * 1000L;
    }

    public long postMs() {
        return postSec * 1000L;
    }

    public long maxTotalBytes() {
        return maxTotalMB * 1024L * 1024L;
    }

    private static double clamp(double v, double lo, double hi) {
        if (Double.isNaN(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }
}
