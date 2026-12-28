package com.ainvr.store;

/**
 * 人员人脸识别配置（settings.json 的 {@code aiRecognition} 子对象）。
 *
 * <p>v2.5.0 新增，默认关闭。开启后对运动事件中的 person 目标做人脸检测与身份匹配，
 * 命中家庭成员则写入事件身份信息；模型为本地 ONNX（YuNet 检测 + SFace 特征）。</p>
 */
public record RecognitionSettings(
        boolean enabled,
        double threshold,
        double margin,
        int minFacePx) {

    public static final RecognitionSettings DEFAULTS =
            new RecognitionSettings(false, 0.55, 0.05, 32);

    public RecognitionSettings {
        threshold = clamp(threshold, 0.30, 0.90);
        margin = clamp(margin, 0.0, 0.30);
        minFacePx = (int) clamp(minFacePx, 16, 240);
    }

    private static double clamp(double v, double lo, double hi) {
        if (Double.isNaN(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }
}
