package com.ainvr.web.service;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.web.service.AudioAnalysisService.Classification;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于 ONNX Runtime 的本地音频事件分类器。
 *
 * <p>当前默认模型为 AST AudioSet（ast-finetuned-audioset-10-10-0.4593-ONNX），
 * 输入 [1,1024,128] log-Mel 特征，输出 527 维 AudioSet logits。分类结果只保留
 * 宝宝哭声（baby_cry）与猫叫声（cat_meow），置信度取对应 AudioSet 类别概率最大值。</p>
 */
@Service
public class OnnxAudioClassifierService implements AudioAnalysisService.Classifier {

    private static final Logger log = LoggerFactory.getLogger(OnnxAudioClassifierService.class);

    /** AudioSet 527 类中与宝宝哭声相关的类别索引。 */
    private static final int[] BABY_CRY_LABELS = {22, 23, 24, 25}; // Crying, sobbing; Baby cry; Whimper; Wail
    /** AudioSet 527 类中与猫叫相关的类别索引。 */
    private static final int[] CAT_MEOW_LABELS = {81, 83, 85}; // Cat; Meow; Caterwaul

    private final AudioModelService models;
    private final AppSettingsStore settings;
    private final Object lock = new Object();
    private volatile OrtEnvironment environment;
    private volatile OrtSession session;
    private volatile long loadedMtime = -1L;
    private volatile long lastFailedMtime = -1L;
    private volatile long lastFailedAt;
    private volatile String loadError = "";

    public OnnxAudioClassifierService(AudioModelService models, AppSettingsStore settings) {
        this.models = models;
        this.settings = settings;
    }

    @Override
    public List<Classification> classify(short[] pcm16k) {
        if (pcm16k == null || pcm16k.length == 0) {
            return List.of();
        }
        Path model = models.classifierModelPath();
        if (!Files.isRegularFile(model) || !Files.isReadable(model)) {
            return List.of();
        }
        try {
            synchronized (lock) {
                session = ensureSession(model);
                if (session == null) {
                    return List.of();
                }
                float[] input = AstFeatureExtractor.extract(pcm16k);
                long[] shape = {1, AstFeatureExtractor.MAX_FRAMES, AstFeatureExtractor.MEL_BINS};
                try (OnnxTensor tensor = OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), shape);
                     OrtSession.Result result = session.run(Map.of("input_values", tensor))) {
                    float[] logits = firstRow(result);
                    if (logits.length == 0) {
                        return List.of();
                    }
                    List<Classification> out = new ArrayList<>(2);
                    double baby = sumProbability(logits, BABY_CRY_LABELS);
                    double cat = sumProbability(logits, CAT_MEOW_LABELS);
                    if (baby > 0) {
                        out.add(new Classification("baby_cry", baby));
                    }
                    if (cat > 0) {
                        out.add(new Classification("cat_meow", cat));
                    }
                    return out;
                }
            }
        } catch (Throwable error) {
            log.warn("音频分类推理失败：{}", error.toString());
            return List.of();
        }
    }

    private OrtSession ensureSession(Path model) throws IOException, OrtException {
        long mtime;
        try {
            mtime = Files.getLastModifiedTime(model).toMillis();
        } catch (IOException error) {
            mtime = -1L;
        }
        if (session != null && loadedMtime == mtime) {
            return session;
        }
        if (mtime == lastFailedMtime && System.currentTimeMillis() - lastFailedAt < 60_000L) {
            return null;
        }
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        try {
            OrtSession.SessionOptions options = new OrtSession.SessionOptions();
            int threads = 2;
            try {
                threads = Math.max(1, Math.min(4, settings.audioSettings().cpuThreads()));
            } catch (RuntimeException ignored) {
            }
            options.setIntraOpNumThreads(threads);
            OrtSession next = env.createSession(model.toString(), options);
            OrtSession old = session;
            session = next;
            environment = env;
            loadedMtime = mtime;
            loadError = "";
            if (old != null) {
                try {
                    old.close();
                } catch (Exception ignored) {
                }
            }
            log.info("音频分类模型已加载：{}", model);
            return next;
        } catch (OrtException | RuntimeException error) {
            lastFailedMtime = mtime;
            lastFailedAt = System.currentTimeMillis();
            loadError = error.getMessage() == null ? error.toString() : error.getMessage();
            log.warn("音频分类模型加载失败：{}", loadError);
            return null;
        }
    }

    private static float[] firstRow(OrtSession.Result result) throws OrtException {
        Object value = result.get(0).getValue();
        if (value instanceof float[][] rows && rows.length > 0 && rows[0] != null) {
            return rows[0];
        }
        if (value instanceof float[] flat) {
            return flat;
        }
        return new float[0];
    }

    /** 同类多个 AudioSet 标签的概率求和，避免单个近义标签概率被稀释。 */
    private static double sumProbability(float[] logits, int[] labels) {
        double maxLogit = Double.NEGATIVE_INFINITY;
        for (float v : logits) {
            if (v > maxLogit) {
                maxLogit = v;
            }
        }
        double sum = 0.0;
        for (float v : logits) {
            sum += Math.exp(v - maxLogit);
        }
        if (sum <= 0.0 || Double.isNaN(sum)) {
            return 0.0;
        }
        double total = 0.0;
        for (int label : labels) {
            if (label >= 0 && label < logits.length) {
                total += Math.exp(logits[label] - maxLogit) / sum;
            }
        }
        return Math.min(1.0, total);
    }

    @Override
    public Map<String, Object> status() {
        Path model = models.classifierModelPath();
        boolean available = Files.isRegularFile(model) && Files.isReadable(model);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("classifier", getClass().getSimpleName());
        out.put("modelAvailable", available);
        out.put("model", model.toString());
        out.put("ready", available && loadError.isEmpty());
        out.put("error", loadError);
        return out;
    }

    @PreDestroy
    void shutdown() {
        synchronized (lock) {
            OrtSession old = session;
            session = null;
            if (old != null) {
                try {
                    old.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
