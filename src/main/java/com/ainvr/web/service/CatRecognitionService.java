package com.ainvr.web.service;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.ainvr.store.DataDir;
import com.ainvr.store.IdentityStore;
import com.ainvr.store.IdentityStore.Identity;
import com.ainvr.store.IdentityStore.MatchResult;
import com.ainvr.store.IdentityStore.Sample;
import com.ainvr.store.RecognitionSettings;
import com.ainvr.web.api.ApiException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 家猫个体识别（v2.5.0 P2）：对 AI 粗分类检出的 cat 框裁剪 224×224 猫图，
 * 用 NekoNet（EfficientNetV2-B0 128 维特征 ONNX，triplet loss 训练）提取特征，
 * 与身份库 kind=cat 的样本做余弦匹配。
 *
 * <p>模型文件按需下载到数据目录 {@code models/effnetv2_b0_128.onnx}，也可手动放置。
 * 输入 [1,3,224,224] RGB，按 ImageNet 均值/方差归一化（NekoNet 官方 transform）；
 * 输出 [1,128] 特征向量。全部本地 CPU 推理，不上传云端。</p>
 */
@Service
public class CatRecognitionService {

    private static final Logger log = LoggerFactory.getLogger(CatRecognitionService.class);

    public static final String MODEL_FILE = "effnetv2_b0_128.onnx";
    public static final String DEFAULT_MODEL_URL =
            "https://github.com/tokudayo/NekoNet/releases/download/v1.1/effnetv2_b0_128.onnx";
    private static final long MIN_MODEL_BYTES = 5_000_000L;
    private static final int INPUT_SIZE = 224;

    private static final float[] MEAN = {0.485f, 0.456f, 0.406f};
    private static final float[] STD = {0.229f, 0.224f, 0.225f};

    /** 一只猫的匹配结果；box 为传入的归一化框 [top,left,bottom,right]。 */
    public record CatMatch(float top, float left, float bottom, float right,
                           boolean known, String identityId, String identityName,
                           double matchScore, double secondScore) {
    }

    public record EnrollResult(Sample sample, float boxScore, float[] box) {
    }

    private final IdentityStore identities;
    private final com.ainvr.store.AppSettingsStore settingsStore;
    private final Path modelsDir;
    private final Object inferenceLock = new Object();

    private OrtEnvironment env;
    private OrtSession session;
    private boolean unavailable;

    private volatile boolean downloading;
    private volatile long dlReceived;
    private volatile long dlTotal;
    private volatile String dlError;

    @Autowired
    public CatRecognitionService(IdentityStore identities,
                                 com.ainvr.store.AppSettingsStore settingsStore) {
        this(identities, settingsStore, DataDir.get().resolve("models"));
    }

    CatRecognitionService(IdentityStore identities,
                          com.ainvr.store.AppSettingsStore settingsStore, Path modelsDir) {
        this.identities = identities;
        this.settingsStore = settingsStore;
        this.modelsDir = modelsDir;
    }

    @PreDestroy
    public void shutdown() {
        synchronized (inferenceLock) {
            if (session != null) {
                try {
                    session.close();
                } catch (Exception ignore) {
                    // ignore
                }
                session = null;
            }
        }
    }

    public Path modelPath() {
        return modelsDir.resolve(MODEL_FILE);
    }

    public Map<String, Object> status() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("catReady", Files.isRegularFile(modelPath()));
        m.put("catModelUrl", effectiveModelUrl());
        m.put("catModelDefaultUrl", DEFAULT_MODEL_URL);
        m.put("catDownloading", downloading);
        if (downloading) {
            m.put("catDownloadReceived", dlReceived);
            m.put("catDownloadTotal", dlTotal);
            m.put("catDownloadProgress", dlTotal > 0
                    ? Math.min(100, Math.round(dlReceived * 100.0 / dlTotal)) : -1);
        }
        if (dlError != null) {
            m.put("catDownloadError", dlError);
        }
        return m;
    }

    /** 生效的猫模型下载地址：配置了自定义地址则用自定义，否则用内置默认。 */
    public String effectiveModelUrl() {
        String u = settingsStore.recognitionSettings().catModelUrl();
        return u == null || u.isBlank() ? DEFAULT_MODEL_URL : u.trim();
    }

    /** 开始后台下载猫特征模型；已存在或下载中返回 false。 */
    public synchronized boolean startModelDownload() {
        return startModelDownload(false);
    }

    /** force=true 时覆盖重新下载已有模型（用于切换自定义下载地址后重试）。 */
    public synchronized boolean startModelDownload(boolean force) {
        if (downloading) {
            return false;
        }
        if (!force && Files.isRegularFile(modelPath())) {
            return false;
        }
        String url = effectiveModelUrl();
        downloading = true;
        dlError = null;
        dlReceived = 0;
        dlTotal = 0;
        Thread t = new Thread(() -> runDownload(url), "cat-model-download");
        t.setDaemon(true);
        t.start();
        log.info("开始下载猫个体识别模型：{}", url);
        return true;
    }

    private void runDownload(String url) {
        Path dst = modelPath();
        Path tmp = dst.resolveSibling(dst.getFileName() + ".part");
        try {
            Files.createDirectories(modelsDir);
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(20))
                    .build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMinutes(20))
                    .header("User-Agent", "aiNVR/2.5")
                    .GET().build();
            HttpResponse<InputStream> resp = client.send(req,
                    HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() / 100 != 2) {
                throw new IOException("HTTP " + resp.statusCode());
            }
            dlTotal = resp.headers().firstValueAsLong("Content-Length").orElse(-1);
            long received = 0;
            try (InputStream in = resp.body();
                 java.io.OutputStream out = Files.newOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    received += n;
                    dlReceived = received;
                }
            }
            if (received < MIN_MODEL_BYTES) {
                Files.deleteIfExists(tmp);
                throw new IOException("下载内容仅 " + received + " 字节，不是有效的模型文件");
            }
            Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
            synchronized (inferenceLock) {
                if (session != null) {
                    try {
                        session.close();
                    } catch (Exception ignore) {
                        // ignore
                    }
                    session = null;
                }
                unavailable = false;
            }
            log.info("猫识别模型下载完成：{}（{} KB）", dst.getFileName(), received / 1024);
        } catch (Exception e) {
            dlError = e.toString();
            log.warn("猫识别模型下载失败：{}", e.toString());
        } finally {
            downloading = false;
        }
    }

    private OrtSession session() {
        if (session != null) return session;
        if (unavailable) return null;
        try {
            if (!Files.isRegularFile(modelPath())) return null;
            if (env == null) env = OrtEnvironment.getEnvironment();
            session = env.createSession(modelPath().toString(), new OrtSession.SessionOptions());
            log.info("猫个体识别模型已加载（NekoNet EfficientNetV2-B0 128，{} KB）",
                    Files.size(modelPath()) / 1024);
            return session;
        } catch (Throwable t) {
            unavailable = true;
            log.error("猫识别模型加载失败：{}", t.toString());
            return null;
        }
    }

    /**
     * 对已由粗分类检出的猫框做个体识别。
     *
     * @param jpeg  事件快照/图片
     * @param boxes 归一化框列表，每项 [top,left,bottom,right]
     * @return 与 boxes 顺序一致的匹配结果；未开启/模型缺失/解码失败返回空列表
     */
    public List<CatMatch> recognize(byte[] jpeg, List<float[]> boxes) {
        RecognitionSettings cfg = settingsStore.recognitionSettings();
        if (!cfg.catRecognitionEnabled() || jpeg == null || jpeg.length == 0
                || boxes == null || boxes.isEmpty()) {
            return List.of();
        }
        synchronized (inferenceLock) {
            OrtSession s = session();
            if (s == null) {
                return List.of();
            }
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(jpeg));
                if (img == null) {
                    return List.of();
                }
                int minPx = cfg.minCatPx();
                List<CatMatch> out = new ArrayList<>();
                for (float[] box : boxes) {
                    int[] px = toPixelBox(img, box);
                    if (px == null) {
                        out.add(unknownMatch(box));
                        continue;
                    }
                    int bw = px[2] - px[0];
                    int bh = px[3] - px[1];
                    if (Math.min(bw, bh) < minPx) {
                        out.add(unknownMatch(box));
                        continue;
                    }
                    float[] emb = embedding(img, px);
                    MatchResult mr = identities.match(emb, cfg.catThreshold(), cfg.catMargin(), "cat");
                    out.add(new CatMatch(clamp01(box[0]), clamp01(box[1]),
                            clamp01(box[2]), clamp01(box[3]),
                            mr.known(), mr.identityId(), mr.name(), mr.score(), mr.secondScore()));
                }
                return out;
            } catch (Exception e) {
                log.warn("猫个体识别失败：{}", e.toString());
                return List.of();
            }
        }
    }

    /**
     * 用指定猫框注册一个身份样本（通常框由粗分类从监控图片/事件快照中检出）。
     */
    public EnrollResult enroll(String identityId, byte[] jpeg, float[] box, String source) {
        Identity id = identities.get(identityId)
                .orElseThrow(() -> ApiException.notFound("身份不存在：" + identityId));
        if (jpeg == null || jpeg.length == 0) {
            throw ApiException.badRequest("图片内容为空");
        }
        synchronized (inferenceLock) {
            OrtSession s = session();
            if (s == null) {
                throw ApiException.badRequest("猫识别模型未就绪，请先在设置页下载模型或放入 models/ 目录");
            }
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(jpeg));
                if (img == null) {
                    throw ApiException.badRequest("图片格式无法解析");
                }
                int[] px = toPixelBox(img, box);
                if (px == null) {
                    throw ApiException.badRequest("猫检测框无效");
                }
                float[] emb = embedding(img, px);
                byte[] thumb = makeThumb(img, px);
                Sample sample = identities.addSample(id.id(), emb, thumb, source).orElseThrow(
                        () -> new IllegalStateException("保存猫样本人脸特征失败"));
                return new EnrollResult(sample, 1f, box);
            } catch (ApiException e) {
                throw e;
            } catch (Exception e) {
                throw ApiException.badRequest("猫样本注册失败：" + e.getMessage());
            }
        }
    }

    private static CatMatch unknownMatch(float[] box) {
        if (box == null || box.length < 4) {
            return new CatMatch(0, 0, 0, 0, false, "", "", 0, 0);
        }
        return new CatMatch(clamp01(box[0]), clamp01(box[1]),
                clamp01(box[2]), clamp01(box[3]), false, "", "", 0, 0);
    }

    /** 归一化框 → 原图像素框 [x0,y0,x1,y1]（外扩 8% 余量）。 */
    private static int[] toPixelBox(BufferedImage img, float[] box) {
        if (box == null || box.length < 4) {
            return null;
        }
        int w = img.getWidth(), h = img.getHeight();
        float top = clamp01(Math.min(box[0], box[2]));
        float left = clamp01(Math.min(box[1], box[3]));
        float bottom = clamp01(Math.max(box[0], box[2]));
        float right = clamp01(Math.max(box[1], box[3]));
        float padX = (right - left) * 0.08f;
        float padY = (bottom - top) * 0.08f;
        int x0 = Math.max(0, Math.round((left - padX) * w));
        int y0 = Math.max(0, Math.round((top - padY) * h));
        int x1 = Math.min(w, Math.round((right + padX) * w));
        int y1 = Math.min(h, Math.round((bottom + padY) * h));
        if (x1 <= x0 || y1 <= y0) {
            return null;
        }
        return new int[]{x0, y0, x1, y1};
    }

    private float[] embedding(BufferedImage img, int[] px) throws OrtException {
        BufferedImage crop = cropResize(img, px, INPUT_SIZE);
        float[] input = new float[3 * INPUT_SIZE * INPUT_SIZE];
        int plane = INPUT_SIZE * INPUT_SIZE;
        int[] rgb = crop.getRGB(0, 0, INPUT_SIZE, INPUT_SIZE, null, 0, INPUT_SIZE);
        for (int i = 0; i < rgb.length; i++) {
            int p = rgb[i];
            int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
            input[i] = (r / 255f - MEAN[0]) / STD[0];
            input[plane + i] = (g / 255f - MEAN[1]) / STD[1];
            input[2 * plane + i] = (b / 255f - MEAN[2]) / STD[2];
        }
        FloatBuffer fb = ByteBuffer.allocateDirect(input.length * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(input);
        fb.rewind();
        OnnxTensor tensor = OnnxTensor.createTensor(OrtEnvironment.getEnvironment(),
                fb, new long[]{1, 3, INPUT_SIZE, INPUT_SIZE});
        try (OrtSession.Result res = session().run(Map.of("input", tensor))) {
            OnnxTensor out = (OnnxTensor) res.get("output").orElseThrow();
            FloatBuffer ob = out.getFloatBuffer();
            float[] raw = new float[ob.remaining()];
            ob.get(raw);
            return IdentityStore.normalize(raw);
        } finally {
            tensor.close();
        }
    }

    private static BufferedImage cropResize(BufferedImage img, int[] px, int size) {
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(img, 0, 0, size, size, px[0], px[1], px[2], px[3], null);
        } finally {
            g.dispose();
        }
        return out;
    }

    private static byte[] makeThumb(BufferedImage img, int[] px) throws IOException {
        BufferedImage thumb = cropResize(img, px, 160);
        Graphics2D g = thumb.createGraphics();
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(thumb, "jpg", out);
        return out.toByteArray();
    }

    private static float clamp01(float v) {
        return v < 0 ? 0 : Math.min(v, 1);
    }
}
