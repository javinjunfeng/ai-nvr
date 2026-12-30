package com.ainvr.web.service;

/**
 * AST（Audio Spectrogram Transformer）音频分类模型的前处理：
 * 16kHz 单声道 PCM → 128 维 Kaldi 风格 log-Mel → 归一化并补齐到 1024 帧（10.24 秒）。
 *
 * <p>与 HuggingFace ASTFeatureExtractor 的 fallback 实现保持一致：25ms 帧长、10ms 帧移、
 * NFFT=512、Hann 窗（非周期）、预加重 0.97、去除帧内直流、20~8000Hz 128 个 mel 滤波器
 * （在 mel 域做三角加权），能量下限 1.192092955078125e-07，最后按 AudioSet 均值/标准差归一化。
 * 输出形状固定为 [1024, 128] 的 float 行优先数组。</p>
 */
final class AstFeatureExtractor {

    static final int SAMPLE_RATE = 16_000;
    static final int FRAME_LENGTH = 400;
    static final int HOP_LENGTH = 160;
    static final int FFT_LENGTH = 512;
    static final int FREQ_BINS = FFT_LENGTH / 2 + 1;
    static final int MEL_BINS = 128;
    static final int MAX_FRAMES = 1024;

    private static final double PREEMPHASIS = 0.97;
    private static final double MEL_FLOOR = 1.192092955078125e-07;
    private static final double NORMALIZE_MEAN = -4.2677393;
    private static final double NORMALIZE_STD = 4.5689974;

    private static final double[] WINDOW = hannWindow(FRAME_LENGTH);
    /** [mel][freqBin] */
    private static final double[][] MEL_FILTERS = melFilters();

    private AstFeatureExtractor() {
    }

    static float[] extract(short[] pcm16k) {
        float[] out = new float[MAX_FRAMES * MEL_BINS];
        if (pcm16k == null || pcm16k.length == 0) {
            return out;
        }
        double[] wave = new double[pcm16k.length];
        for (int i = 0; i < pcm16k.length; i++) {
            wave[i] = pcm16k[i] / 32768.0;
        }
        int usable = Math.max(FRAME_LENGTH, wave.length);
        int frames = 1 + (usable - FRAME_LENGTH) / HOP_LENGTH;
        frames = Math.min(frames, MAX_FRAMES);
        double[] re = new double[FFT_LENGTH];
        double[] im = new double[FFT_LENGTH];
        double[] frame = new double[FRAME_LENGTH];
        double[] power = new double[FREQ_BINS];
        for (int t = 0; t < frames; t++) {
            int start = t * HOP_LENGTH;
            for (int i = 0; i < FRAME_LENGTH; i++) {
                int idx = start + i;
                frame[i] = idx < wave.length ? wave[idx] : 0.0;
            }
            double mean = 0.0;
            for (double v : frame) {
                mean += v;
            }
            mean /= FRAME_LENGTH;
            for (int i = 0; i < FRAME_LENGTH; i++) {
                frame[i] -= mean;
            }
            for (int i = FRAME_LENGTH - 1; i >= 1; i--) {
                frame[i] -= PREEMPHASIS * frame[i - 1];
            }
            frame[0] *= 1.0 - PREEMPHASIS;
            for (int i = 0; i < FRAME_LENGTH; i++) {
                re[i] = frame[i] * WINDOW[i];
                im[i] = 0.0;
            }
            for (int i = FRAME_LENGTH; i < FFT_LENGTH; i++) {
                re[i] = 0.0;
                im[i] = 0.0;
            }
            fft(re, im);
            for (int k = 0; k < FREQ_BINS; k++) {
                power[k] = re[k] * re[k] + im[k] * im[k];
            }
            int row = t * MEL_BINS;
            for (int m = 0; m < MEL_BINS; m++) {
                double energy = 0.0;
                double[] filter = MEL_FILTERS[m];
                for (int k = 0; k < FREQ_BINS; k++) {
                    double weight = filter[k];
                    if (weight != 0.0) {
                        energy += weight * power[k];
                    }
                }
                if (energy < MEL_FLOOR) {
                    energy = MEL_FLOOR;
                }
                double logMel = Math.log(energy);
                out[row + m] = (float) ((logMel - NORMALIZE_MEAN) / (NORMALIZE_STD * 2.0));
            }
        }
        return out;
    }

    private static double[] hannWindow(int length) {
        double[] w = new double[length];
        for (int i = 0; i < length; i++) {
            w[i] = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (length - 1));
        }
        return w;
    }

    private static double hertzToMel(double freq) {
        return 1127.0 * Math.log(1.0 + freq / 700.0);
    }

    private static double[][] melFilters() {
        double melMin = hertzToMel(20.0);
        double melMax = hertzToMel(SAMPLE_RATE / 2.0);
        double[] centers = new double[MEL_BINS + 2];
        for (int i = 0; i < centers.length; i++) {
            centers[i] = melMin + (melMax - melMin) * i / (centers.length - 1);
        }
        double fftBinWidth = SAMPLE_RATE / ((FREQ_BINS - 1) * 2.0);
        double[] fftFreqs = new double[FREQ_BINS];
        for (int k = 0; k < FREQ_BINS; k++) {
            fftFreqs[k] = hertzToMel(fftBinWidth * k);
        }
        double[] diff = new double[centers.length - 1];
        for (int i = 0; i < diff.length; i++) {
            diff[i] = centers[i + 1] - centers[i];
        }
        double[][] filters = new double[MEL_BINS][FREQ_BINS];
        for (int m = 0; m < MEL_BINS; m++) {
            for (int k = 0; k < FREQ_BINS; k++) {
                double f = fftFreqs[k];
                double down = (f - centers[m]) / diff[m];
                double up = (centers[m + 2] - f) / diff[m + 1];
                double w = Math.min(down, up);
                filters[m][k] = Math.max(0.0, w);
            }
        }
        return filters;
    }

    /** 原地 radix-2 FFT（长度 512）。 */
    private static void fft(double[] re, double[] im) {
        int n = re.length;
        int j = 0;
        for (int i = 1; i < n; i++) {
            int bit = n >> 1;
            while ((j & bit) != 0) {
                j ^= bit;
                bit >>= 1;
            }
            j ^= bit;
            if (i < j) {
                double tr = re[i];
                re[i] = re[j];
                re[j] = tr;
                double ti = im[i];
                im[i] = im[j];
                im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double angle = -2.0 * Math.PI / len;
            double wRe = Math.cos(angle);
            double wIm = Math.sin(angle);
            for (int i = 0; i < n; i += len) {
                double curRe = 1.0;
                double curIm = 0.0;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k;
                    int b = a + len / 2;
                    double xRe = re[b] * curRe - im[b] * curIm;
                    double xIm = re[b] * curIm + im[b] * curRe;
                    re[b] = re[a] - xRe;
                    im[b] = im[a] - xIm;
                    re[a] += xRe;
                    im[a] += xIm;
                    double nextRe = curRe * wRe - curIm * wIm;
                    curIm = curRe * wIm + curIm * wRe;
                    curRe = nextRe;
                }
            }
        }
    }
}
