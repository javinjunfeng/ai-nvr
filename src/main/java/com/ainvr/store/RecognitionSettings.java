package com.ainvr.store;

/**
 * 身份识别配置（settings.json 的 {@code aiRecognition} 子对象）。
 *
 * <p>v2.5.0 新增，默认关闭。开启后可分别识别家庭成员人脸（YuNet + SFace）与家猫个体
 * （NekoNet 特征）；全部本地 ONNX 推理，不上传云端。</p>
 *
 * <p>v2.5.0 P3 新增 {@code periodicSec}：定时抽帧识别间隔（秒，0=关闭，默认 0）。</p>
 *
 * <p>v2.5.1 新增模型下载地址覆盖：{@code yunetUrl}/{@code sfaceUrl}/{@code catModelUrl}，
 * 留空使用内置默认地址（便于国内网络指定镜像地址）。</p>
 */
public record RecognitionSettings(
        boolean enabled,
        boolean personEnabled,
        boolean catEnabled,
        double threshold,
        double margin,
        int minFacePx,
        double catThreshold,
        double catMargin,
        int minCatPx,
        int periodicSec,
        String yunetUrl,
        String sfaceUrl,
        String catModelUrl) {

    public static final RecognitionSettings DEFAULTS =
            new RecognitionSettings(false, true, true, 0.55, 0.05, 32, 0.60, 0.05, 48, 0,
                    "", "", "");

    /** 兼容 v2.5.0 初版 4 参数（仅人脸）构造：猫识别开关默认开启但主开关默认关闭。 */
    public RecognitionSettings(boolean enabled, double threshold, double margin, int minFacePx) {
        this(enabled, true, true, threshold, margin, minFacePx, 0.60, 0.05, 48, 0,
                "", "", "");
    }

    /** 兼容 v2.5.0 P2 9 参数构造（无定时抽帧与自定义下载地址）。 */
    public RecognitionSettings(boolean enabled, boolean personEnabled, boolean catEnabled,
                               double threshold, double margin, int minFacePx,
                               double catThreshold, double catMargin, int minCatPx) {
        this(enabled, personEnabled, catEnabled, threshold, margin, minFacePx,
                catThreshold, catMargin, minCatPx, 0, "", "", "");
    }

    /** 兼容 v2.5.0 P3 10 参数构造（无自定义下载地址）。 */
    public RecognitionSettings(boolean enabled, boolean personEnabled, boolean catEnabled,
                               double threshold, double margin, int minFacePx,
                               double catThreshold, double catMargin, int minCatPx,
                               int periodicSec) {
        this(enabled, personEnabled, catEnabled, threshold, margin, minFacePx,
                catThreshold, catMargin, minCatPx, periodicSec, "", "", "");
    }

    public RecognitionSettings {
        threshold = clamp(threshold, 0.30, 0.90);
        margin = clamp(margin, 0.0, 0.30);
        minFacePx = (int) clamp(minFacePx, 16, 240);
        catThreshold = clamp(catThreshold, 0.30, 0.95);
        catMargin = clamp(catMargin, 0.0, 0.30);
        minCatPx = (int) clamp(minCatPx, 16, 600);
        periodicSec = (int) clamp(periodicSec, 0, 3600);
        yunetUrl = clean(yunetUrl);
        sfaceUrl = clean(sfaceUrl);
        catModelUrl = clean(catModelUrl);
    }

    public boolean personRecognitionEnabled() {
        return enabled && personEnabled;
    }

    public boolean catRecognitionEnabled() {
        return enabled && catEnabled;
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    private static double clamp(double v, double lo, double hi) {
        if (Double.isNaN(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }
}
