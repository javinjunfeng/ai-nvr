package com.ainvr.web.service;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.ainvr.store.DataDir;
import com.ainvr.store.IdentityStore;
import com.ainvr.store.RecognitionSettings;
import com.ainvr.store.IdentityStore.Identity;
import com.ainvr.store.IdentityStore.MatchResult;
import com.ainvr.store.IdentityStore.Sample;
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
import java.io.File;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 家庭成员人脸识别（v2.5.0，默认关闭）：YuNet 人脸检测 + SFace 128 维特征 + 身份库匹配。
 *
 * <p>模型文件按需下载到数据目录 {@code models/}：
 * {@code face_detection_yunet_2023mar.onnx} 与 {@code face_recognition_sface_2021dec.onnx}；
 * 也可手动放置。模型来自 OpenCV Zoo（YuNet MIT / SFace Apache-2.0，按上游许可证使用）。
 * 推理全部本地 CPU 完成，不上传云端。</p>
 *
 * <p><b>流程</b>：JPEG → 640×640 letterbox → YuNet 输出 cls/obj/bbox/kps 解码 + NMS →
 * 取 5 点关键点做相似变换对齐到 112×112 → SFace 输出 128 维特征并 L2 归一化 →
 * 与 {@link IdentityStore} 中样本余弦相似度匹配（阈值 + top1/top2 间隔）。</p>
 */
@Service
public class FaceRecognitionService {

    private static final Logger log = LoggerFactory.getLogger(FaceRecognitionService.class);

    public static final String YUNET_FILE = "face_detection_yunet_2023mar.onnx";
    public static final String SFACE_FILE = "face_recognition_sface_2021dec.onnx";
    public static final String DEFAULT_YUNET_URL =
            "https://github.com/opencv/opencv_zoo/raw/main/models/face_detection_yunet/face_detection_yunet_2023mar.onnx";
    public static final String DEFAULT_SFACE_URL =
            "https://github.com/opencv/opencv_zoo/raw/main/models/face_recognition_sface/face_recognition_sface_2021dec.onnx";

    private static final int YUNET_SIZE = 640;
    private static final float DET_SCORE = 0.55f;
    private static final float NMS_IOU = 0.30f;
    private static final int[] STRIDES = {8, 16, 32};
    private static final long MIN_YUNET_BYTES = 100_000L;
    private static final long MIN_SFACE_BYTES = 5_000_000L;

    /** OpenCV FaceRecognizerSF 标准 112×112 目标关键点。 */
    private static final float[][] DST_112 = {
            {38.2946f, 51.6963f}, {73.5318f, 51.5014f}, {56.0252f, 71.7366f},
            {41.5493f, 92.3655f}, {70.7299f, 92.2041f}
    };

    /** YuNet 检测到的一张人脸（坐标为原图像素）。 */
    public record FaceBox(float x, float y, float w, float h, float[] landmarks, float score) {
    }

    /** 识别结果；box 为原图像素坐标，imageW/imageH 用于归一化。 */
    public record FaceMatch(float x, float y, float w, float h, float faceScore,
                            int imageW, int imageH,
                            boolean known, String identityId, String identityName,
                            double matchScore, double secondScore) {
    }

    /** 注册样本结果。 */
    public record EnrollResult(Sample sample, int faceCount, float faceScore) {
    }

    private final IdentityStore identities;
    private final com.ainvr.store.AppSettingsStore settingsStore;
    private final Path modelsDir;
    private final Object inferenceLock = new Object();

    private OrtEnvironment env;
    private OrtSession yunetSession;
    private OrtSession sfaceSession;
    private boolean yunetUnavailable;
    private boolean sfaceUnavailable;

    private volatile boolean yunetDownloading;
    private volatile boolean sfaceDownloading;
    private volatile long yunetReceived;
    private volatile long yunetTotal;
    private volatile long sfaceReceived;
    private volatile long sfaceTotal;
    private volatile String yunetError;
    private volatile String sfaceError;

    @Autowired
    public FaceRecognitionService(IdentityStore identities,
                                  com.ainvr.store.AppSettingsStore settingsStore) {
        this(identities, settingsStore, DataDir.get().resolve("models"));
    }

    /** 测试可指定模型目录。 */
    FaceRecognitionService(IdentityStore identities,
                           com.ainvr.store.AppSettingsStore settingsStore, Path modelsDir) {
        this.identities = identities;
        this.settingsStore = settingsStore;
        this.modelsDir = modelsDir;
    }

    @PreDestroy
    public void shutdown() {
        synchronized (inferenceLock) {
            closeQuietly(yunetSession);
            closeQuietly(sfaceSession);
            yunetSession = null;
            sfaceSession = null;
        }
    }

    private static void closeQuietly(OrtSession s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignore) {
                // ignore
            }
        }
    }

    // ===================== 模型状态与下载 =====================

    public Map<String, Object> status() {
        RecognitionSettings cfg = settingsStore.recognitionSettings();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", cfg.enabled());
        m.put("personEnabled", cfg.personEnabled());
        m.put("catEnabled", cfg.catEnabled());
        m.put("threshold", cfg.threshold());
        m.put("margin", cfg.margin());
        m.put("minFacePx", cfg.minFacePx());
        m.put("catThreshold", cfg.catThreshold());
        m.put("catMargin", cfg.catMargin());
        m.put("minCatPx", cfg.minCatPx());
        m.put("yunetReady", Files.isRegularFile(yunetPath()));
        m.put("sfaceReady", Files.isRegularFile(sfacePath()));
        m.put("modelsDir", modelsDir.toAbsolutePath().toString());
        m.put("yunetUrl", effectiveYunetUrl());
        m.put("sfaceUrl", effectiveSfaceUrl());
        m.put("yunetDefaultUrl", DEFAULT_YUNET_URL);
        m.put("sfaceDefaultUrl", DEFAULT_SFACE_URL);
        m.put("yunetDownloading", yunetDownloading);
        if (yunetDownloading) {
            m.put("yunetDownloadReceived", yunetReceived);
            m.put("yunetDownloadTotal", yunetTotal);
            m.put("yunetDownloadProgress", yunetTotal > 0
                    ? Math.min(100, Math.round(yunetReceived * 100.0 / yunetTotal)) : -1);
        }
        if (yunetError != null) {
            m.put("yunetDownloadError", yunetError);
        }
        m.put("sfaceDownloading", sfaceDownloading);
        if (sfaceDownloading) {
            m.put("sfaceDownloadReceived", sfaceReceived);
            m.put("sfaceDownloadTotal", sfaceTotal);
            m.put("sfaceDownloadProgress", sfaceTotal > 0
                    ? Math.min(100, Math.round(sfaceReceived * 100.0 / sfaceTotal)) : -1);
        }
        if (sfaceError != null) {
            m.put("sfaceDownloadError", sfaceError);
        }
        boolean anyDownloading = yunetDownloading || sfaceDownloading;
        m.put("downloading", anyDownloading);
        if (anyDownloading) {
            boolean useYunet = yunetDownloading;
            long received = useYunet ? yunetReceived : sfaceReceived;
            long total = useYunet ? yunetTotal : sfaceTotal;
            m.put("downloadReceived", received);
            m.put("downloadTotal", total);
            m.put("downloadProgress", total > 0
                    ? Math.min(100, Math.round(received * 100.0 / total)) : -1);
        }
        String err = yunetError != null ? yunetError : sfaceError;
        if (err != null) {
            m.put("downloadError", err);
        }
        m.put("identityCount", identities.list().size());
        return m;
    }

    private Path yunetPath() {
        return modelsDir.resolve(YUNET_FILE);
    }

    private Path sfacePath() {
        return modelsDir.resolve(SFACE_FILE);
    }

    /** 生效的 YuNet 下载地址：配置了自定义地址则用自定义，否则用内置默认。 */
    public String effectiveYunetUrl() {
        String u = settingsStore.recognitionSettings().yunetUrl();
        return u == null || u.isBlank() ? DEFAULT_YUNET_URL : u.trim();
    }

    /** 生效的 SFace 下载地址。 */
    public String effectiveSfaceUrl() {
        String u = settingsStore.recognitionSettings().sfaceUrl();
        return u == null || u.isBlank() ? DEFAULT_SFACE_URL : u.trim();
    }

    /** 开始后台下载缺失的人脸模型；全部就绪时返回 false。 */
    public synchronized boolean startModelDownload() {
        return startModelDownload(false);
    }

    /** force=true 时覆盖重新下载已有模型（用于切换自定义下载地址后重试）。 */
    public synchronized boolean startModelDownload(boolean force) {
        boolean a = startYunetDownload(force);
        boolean b = startSfaceDownload(force);
        return a || b;
    }

    /** 单独下载 YuNet 人脸检测模型；已在下载或（非强制时）已就绪返回 false。 */
    public synchronized boolean startYunetDownload(boolean force) {
        if (yunetDownloading) {
            return false;
        }
        if (!force && Files.isRegularFile(yunetPath())) {
            return false;
        }
        yunetDownloading = true;
        yunetError = null;
        yunetReceived = 0;
        yunetTotal = 0;
        String url = effectiveYunetUrl();
        Thread t = new Thread(() -> runModelDownload(true, url, yunetPath(), MIN_YUNET_BYTES),
                "yunet-model-download");
        t.setDaemon(true);
        t.start();
        log.info("开始下载 YuNet 人脸检测模型：{}", url);
        return true;
    }

    /** 单独下载 SFace 人脸特征模型；已在下载或（非强制时）已就绪返回 false。 */
    public synchronized boolean startSfaceDownload(boolean force) {
        if (sfaceDownloading) {
            return false;
        }
        if (!force && Files.isRegularFile(sfacePath())) {
            return false;
        }
        sfaceDownloading = true;
        sfaceError = null;
        sfaceReceived = 0;
        sfaceTotal = 0;
        String url = effectiveSfaceUrl();
        Thread t = new Thread(() -> runModelDownload(false, url, sfacePath(), MIN_SFACE_BYTES),
                "sface-model-download");
        t.setDaemon(true);
        t.start();
        log.info("开始下载 SFace 人脸特征模型：{}", url);
        return true;
    }

    private void runModelDownload(boolean yunet, String url, Path dst, long minBytes) {
        try {
            Files.createDirectories(modelsDir);
            downloadOne(url, dst, minBytes, yunet);
            synchronized (inferenceLock) {
                if (yunet) {
                    closeQuietly(yunetSession);
                    yunetSession = null;
                    yunetUnavailable = false;
                } else {
                    closeQuietly(sfaceSession);
                    sfaceSession = null;
                    sfaceUnavailable = false;
                }
            }
            log.info("模型下载完成：{}", dst.getFileName());
        } catch (Exception e) {
            if (yunet) {
                yunetError = e.toString();
            } else {
                sfaceError = e.toString();
            }
            log.warn("{} 模型下载失败：{}", yunet ? "YuNet" : "SFace", e.toString());
        } finally {
            if (yunet) {
                yunetDownloading = false;
            } else {
                sfaceDownloading = false;
            }
        }
    }

    private void downloadOne(String url, Path dst, long minBytes, boolean yunet)
            throws IOException, InterruptedException {
        Path tmp = dst.resolveSibling(dst.getFileName() + ".part");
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
            throw new IOException("HTTP " + resp.statusCode() + "（" + url + "）");
        }
        long total = resp.headers().firstValueAsLong("Content-Length").orElse(-1);
        if (yunet) {
            yunetTotal = total;
        } else {
            sfaceTotal = total;
        }
        long received = 0;
        try (InputStream in = resp.body();
             java.io.OutputStream out = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                received += n;
                if (yunet) {
                    yunetReceived = received;
                } else {
                    sfaceReceived = received;
                }
            }
        }
        if (received < minBytes) {
            Files.deleteIfExists(tmp);
            throw new IOException("下载内容仅 " + received + " 字节，不是有效的模型文件");
        }
        Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
        log.info("模型已下载：{}（{} KB）", dst.getFileName(), received / 1024);
    }

    // ===================== 推理入口 =====================

    /** 对事件快照/上传图片做人脸检测 + 身份匹配；未开启或模型缺失返回空列表。 */
    public List<FaceMatch> recognize(byte[] jpeg) {
        RecognitionSettings cfg = settingsStore.recognitionSettings();
        if (!cfg.personRecognitionEnabled() || jpeg == null || jpeg.length == 0) {
            return List.of();
        }
        synchronized (inferenceLock) {
            OrtSession det = yunetSession();
            OrtSession rec = sfaceSession();
            if (det == null || rec == null) {
                return List.of();
            }
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(jpeg));
                if (img == null) {
                    return List.of();
                }
                List<FaceBox> faces = detectFaces(img, cfg.minFacePx());
                List<FaceMatch> out = new ArrayList<>();
                for (FaceBox f : faces) {
                    try {
                        float[] emb = extractEmbedding(img, f);
                        MatchResult mr = identities.match(emb, cfg.threshold(), cfg.margin(), "person");
                        out.add(new FaceMatch(f.x(), f.y(), f.w(), f.h(), f.score(),
                                img.getWidth(), img.getHeight(),
                                mr.known(), mr.identityId(), mr.name(), mr.score(), mr.secondScore()));
                    } catch (Exception e) {
                        log.debug("人脸特征提取失败：{}", e.toString());
                    }
                }
                out.sort(Comparator.comparingDouble(FaceMatch::faceScore).reversed());
                return out;
            } catch (Exception e) {
                log.warn("人脸识别失败：{}", e.toString());
                return List.of();
            }
        }
    }

    /**
     * 在整帧中的指定区域（归一化 top/left/bottom/right，通常是人员框）放大后识别人脸。
     * 用于远景小脸：先在整帧检测人员，再裁出人员区域送入 YuNet，避免 4K 画面缩放后脸部只剩几像素。
     */
    public FaceMatch recognizeRegion(byte[] jpeg, float[] normalizedBox) {
        RecognitionSettings cfg = settingsStore.recognitionSettings();
        if (!cfg.personRecognitionEnabled() || jpeg == null || jpeg.length == 0) {
            return null;
        }
        synchronized (inferenceLock) {
            OrtSession det = yunetSession();
            OrtSession rec = sfaceSession();
            if (det == null || rec == null) {
                return null;
            }
            try {
                BufferedImage full = ImageIO.read(new ByteArrayInputStream(jpeg));
                if (full == null) {
                    return null;
                }
                CropResult crop = cropRegion(full, normalizedBox);
                if (crop == null) {
                    return null;
                }
                List<FaceBox> faces = detectFaces(crop.image(), 16);
                if (faces.isEmpty()) {
                    return null;
                }
                FaceBox best = faces.get(0);
                for (FaceBox f : faces) {
                    if (f.w() * f.h() > best.w() * best.h()) {
                        best = f;
                    }
                }
                float[] emb = extractEmbedding(crop.image(), best);
                MatchResult mr = identities.match(emb, cfg.threshold(), cfg.margin(), "person");
                float scaleX = crop.scale();
                float scaleY = crop.scale();
                return new FaceMatch(crop.x() + best.x() / scaleX,
                        crop.y() + best.y() / scaleY,
                        best.w() / scaleX, best.h() / scaleY, best.score(),
                        full.getWidth(), full.getHeight(),
                        mr.known(), mr.identityId(), mr.name(), mr.score(), mr.secondScore());
            } catch (Throwable error) {
                log.debug("区域人脸识别失败：{}", error.toString());
                return null;
            }
        }
    }

    /** 在人员区域放大后注册样本，用于从远景事件快照补充身份样本。 */
    public EnrollResult enrollRegion(String identityId, byte[] jpeg, float[] normalizedBox, String source) {
        Identity id = identities.get(identityId)
                .orElseThrow(() -> ApiException.notFound("身份不存在：" + identityId));
        if (jpeg == null || jpeg.length == 0) {
            throw ApiException.badRequest("图片内容为空");
        }
        synchronized (inferenceLock) {
            OrtSession det = yunetSession();
            OrtSession rec = sfaceSession();
            if (det == null || rec == null) {
                throw ApiException.badRequest("人脸识别模型未就绪，请先在设置页下载模型或放入 models/ 目录");
            }
            try {
                BufferedImage full = ImageIO.read(new ByteArrayInputStream(jpeg));
                if (full == null) {
                    throw ApiException.badRequest("图片格式无法解析");
                }
                CropResult crop = cropRegion(full, normalizedBox);
                if (crop == null) {
                    throw ApiException.badRequest("人员区域无效，无法裁剪人脸");
                }
                List<FaceBox> faces = detectFaces(crop.image(), 16);
                if (faces.isEmpty()) {
                    throw ApiException.badRequest("未检测到可用人脸（人脸过小、侧脸或被遮挡）");
                }
                FaceBox best = faces.get(0);
                for (FaceBox f : faces) {
                    if (f.w() * f.h() > best.w() * best.h()) {
                        best = f;
                    }
                }
                float[] emb = extractEmbedding(crop.image(), best);
                byte[] thumb = makeFaceThumb(crop.image(), best);
                Sample sample = identities.addSample(id.id(), emb, thumb, source).orElseThrow(
                        () -> new IllegalStateException("保存样本人脸特征失败"));
                return new EnrollResult(sample, faces.size(), best.score());
            } catch (ApiException e) {
                throw e;
            } catch (Exception e) {
                throw ApiException.badRequest("人脸注册失败：" + e.getMessage());
            }
        }
    }

    private record CropResult(BufferedImage image, int x, int y, float scale) {
    }

    /** 裁剪归一化人员框并放大到 640 以内，保持比例；不改变原始画面检测结果。 */
    private static CropResult cropRegion(BufferedImage full, float[] box) {
        if (full == null || box == null || box.length != 4) {
            return null;
        }
        float top = Math.max(0f, Math.min(1f, Math.min(box[0], box[2])));
        float left = Math.max(0f, Math.min(1f, Math.min(box[1], box[3])));
        float bottom = Math.max(0f, Math.min(1f, Math.max(box[0], box[2])));
        float right = Math.max(0f, Math.min(1f, Math.max(box[1], box[3])));
        int x1 = (int) Math.floor(left * full.getWidth());
        int y1 = (int) Math.floor(top * full.getHeight());
        int x2 = (int) Math.ceil(right * full.getWidth());
        int y2 = (int) Math.ceil(bottom * full.getHeight());
        if (x2 <= x1 || y2 <= y1) {
            return null;
        }
        int padX = Math.max(8, Math.round((x2 - x1) * 0.15f));
        int padY = Math.max(8, Math.round((y2 - y1) * 0.15f));
        x1 = Math.max(0, x1 - padX);
        y1 = Math.max(0, y1 - padY);
        x2 = Math.min(full.getWidth(), x2 + padX);
        y2 = Math.min(full.getHeight(), y2 + padY);
        int w = x2 - x1;
        int h = y2 - y1;
        if (w < 24 || h < 24) {
            return null;
        }
        float scale = 1f;
        int max = Math.max(w, h);
        if (max < 640) {
            scale = Math.min(3f, 640f / max);
        }
        int dw = Math.max(1, Math.round(w * scale));
        int dh = Math.max(1, Math.round(h * scale));
        BufferedImage out = new BufferedImage(dw, dh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(full.getSubimage(x1, y1, w, h), 0, 0, dw, dh, null);
        } finally {
            g.dispose();
        }
        return new CropResult(out, x1, y1, dw / (float) w);
    }

    /**
     * 从一张图片注册身份样本：检测人脸取最大一张 → 提取特征 → 保存样本与缩略图。
     */
    public EnrollResult enroll(String identityId, byte[] jpeg, String source) {
        Identity id = identities.get(identityId)
                .orElseThrow(() -> ApiException.notFound("身份不存在：" + identityId));
        if (jpeg == null || jpeg.length == 0) {
            throw ApiException.badRequest("图片内容为空");
        }
        RecognitionSettings cfg = settingsStore.recognitionSettings();
        synchronized (inferenceLock) {
            OrtSession det = yunetSession();
            OrtSession rec = sfaceSession();
            if (det == null || rec == null) {
                throw ApiException.badRequest("人脸识别模型未就绪，请先在设置页下载模型或放入 models/ 目录");
            }
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(jpeg));
                if (img == null) {
                    throw ApiException.badRequest("图片格式无法解析");
                }
                int minPx = Math.max(16, Math.min(cfg.minFacePx(), 64));
                List<FaceBox> faces = detectFaces(img, minPx);
                if (faces.isEmpty()) {
                    throw ApiException.badRequest("未检测到可用人脸（人脸过小、侧脸或被遮挡）");
                }
                FaceBox best = faces.get(0);
                for (FaceBox f : faces) {
                    if (f.w() * f.h() > best.w() * best.h()) {
                        best = f;
                    }
                }
                float[] emb = extractEmbedding(img, best);
                byte[] thumb = makeFaceThumb(img, best);
                Sample sample = identities.addSample(id.id(), emb, thumb, source).orElseThrow(
                        () -> new IllegalStateException("保存样本人脸特征失败"));
                return new EnrollResult(sample, faces.size(), best.score());
            } catch (ApiException e) {
                throw e;
            } catch (Exception e) {
                throw ApiException.badRequest("人脸注册失败：" + e.getMessage());
            }
        }
    }

    // ===================== ONNX 会话 =====================

    private OrtSession yunetSession() {
        if (yunetSession != null) return yunetSession;
        if (yunetUnavailable) return null;
        try {
            if (env == null) env = OrtEnvironment.getEnvironment();
            if (!Files.isRegularFile(yunetPath())) return null;
            yunetSession = env.createSession(yunetPath().toString(), new OrtSession.SessionOptions());
            log.info("YuNet 人脸检测模型已加载（{} KB）", Files.size(yunetPath()) / 1024);
            return yunetSession;
        } catch (Throwable t) {
            yunetUnavailable = true;
            log.error("YuNet 模型加载失败：{}", t.toString());
            return null;
        }
    }

    private OrtSession sfaceSession() {
        if (sfaceSession != null) return sfaceSession;
        if (sfaceUnavailable) return null;
        try {
            if (env == null) env = OrtEnvironment.getEnvironment();
            if (!Files.isRegularFile(sfacePath())) return null;
            sfaceSession = env.createSession(sfacePath().toString(), new OrtSession.SessionOptions());
            log.info("SFace 人脸特征模型已加载（{} KB）", Files.size(sfacePath()) / 1024);
            return sfaceSession;
        } catch (Throwable t) {
            sfaceUnavailable = true;
            log.error("SFace 模型加载失败：{}", t.toString());
            return null;
        }
    }

    // ===================== YuNet 检测 =====================

    private List<FaceBox> detectFaces(BufferedImage img, int minFacePx) throws OrtException {
        int w = img.getWidth(), h = img.getHeight();
        float scale = Math.min((float) YUNET_SIZE / w, (float) YUNET_SIZE / h);
        int dw = Math.max(1, Math.round(w * scale));
        int dh = Math.max(1, Math.round(h * scale));
        int padX = (YUNET_SIZE - dw) / 2;
        int padY = (YUNET_SIZE - dh) / 2;

        int[] pixels = img.getRGB(0, 0, w, h, null, 0, w);
        float[] input = new float[3 * YUNET_SIZE * YUNET_SIZE];
        int plane = YUNET_SIZE * YUNET_SIZE;
        for (int my = 0; my < YUNET_SIZE; my++) {
            for (int mx = 0; mx < YUNET_SIZE; mx++) {
                int idx = my * YUNET_SIZE + mx;
                if (mx < padX || mx >= padX + dw || my < padY || my >= padY + dh) {
                    input[idx] = 114f;
                    input[plane + idx] = 114f;
                    input[2 * plane + idx] = 114f;
                    continue;
                }
                int sx = Math.min(w - 1, Math.max(0, (int) ((mx - padX) / scale)));
                int sy = Math.min(h - 1, Math.max(0, (int) ((my - padY) / scale)));
                int p = pixels[sy * w + sx];
                // BGR, 0..255
                input[idx] = p & 0xFF;
                input[plane + idx] = (p >> 8) & 0xFF;
                input[2 * plane + idx] = (p >> 16) & 0xFF;
            }
        }
        OnnxTensor tensor = floatTensor(input, new long[]{1, 3, YUNET_SIZE, YUNET_SIZE});
        List<Candidate> candidates = new ArrayList<>();
        try (OrtSession.Result res = yunetSession.run(Map.of("input", tensor))) {
            for (int stride : STRIDES) {
                int featW = (int) Math.ceil((double) YUNET_SIZE / stride);
                int featH = featW;
                float[] cls = floats(res, "cls_" + stride);
                float[] obj = floats(res, "obj_" + stride);
                float[] bbox = floats(res, "bbox_" + stride);
                float[] kps = floats(res, "kps_" + stride);
                int n = Math.min(cls.length, featW * featH);
                for (int i = 0; i < n; i++) {
                    float c = clamp01(cls[i]);
                    float o = clamp01(obj[i]);
                    float score = (float) Math.sqrt((double) c * o);
                    if (score < DET_SCORE) continue;
                    int col = i % featW;
                    int row = i / featW;
                    float bx = bbox[i * 4];
                    float by = bbox[i * 4 + 1];
                    float bw = (float) Math.exp(bbox[i * 4 + 2]) * stride;
                    float bh = (float) Math.exp(bbox[i * 4 + 3]) * stride;
                    float cx = (col + bx) * stride;
                    float cy = (row + by) * stride;
                    float x = (cx - bw / 2f - padX) / scale;
                    float y = (cy - bh / 2f - padY) / scale;
                    float fw = bw / scale;
                    float fh = bh / scale;
                    if (Math.min(fw, fh) < minFacePx) continue;
                    float[] lms = new float[10];
                    for (int k = 0; k < 5; k++) {
                        float lx = (kps[i * 10 + 2 * k] + col) * stride;
                        float ly = (kps[i * 10 + 2 * k + 1] + row) * stride;
                        lms[2 * k] = (lx - padX) / scale;
                        lms[2 * k + 1] = (ly - padY) / scale;
                    }
                    candidates.add(new Candidate(x, y, fw, fh, lms, score));
                }
            }
        } finally {
            tensor.close();
        }
        candidates.sort((a, b) -> Float.compare(b.score, a.score));
        List<FaceBox> out = new ArrayList<>();
        boolean[] suppressed = new boolean[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            if (suppressed[i]) continue;
            Candidate a = candidates.get(i);
            out.add(new FaceBox(a.x, a.y, a.w, a.h, a.lms, a.score));
            for (int j = i + 1; j < candidates.size(); j++) {
                if (suppressed[j]) continue;
                Candidate b = candidates.get(j);
                if (iou(a.x, a.y, a.w, a.h, b.x, b.y, b.w, b.h) > NMS_IOU) {
                    suppressed[j] = true;
                }
            }
        }
        return out;
    }

    private static final class Candidate {
        final float x, y, w, h, score;
        final float[] lms;

        Candidate(float x, float y, float w, float h, float[] lms, float score) {
            this.x = x; this.y = y; this.w = w; this.h = h; this.lms = lms; this.score = score;
        }
    }

    private static float iou(float ax, float ay, float aw, float ah,
                             float bx, float by, float bw, float bh) {
        float x1 = Math.max(ax, bx), y1 = Math.max(ay, by);
        float x2 = Math.min(ax + aw, bx + bw), y2 = Math.min(ay + ah, by + bh);
        float inter = Math.max(0, x2 - x1) * Math.max(0, y2 - y1);
        float union = aw * ah + bw * bh - inter;
        return union <= 0 ? 0 : inter / union;
    }

    // ===================== 对齐 + SFace 特征 =====================

    private float[] extractEmbedding(BufferedImage img, FaceBox face) throws OrtException {
        BufferedImage aligned = alignFace(img, face.landmarks());
        int size = 112;
        float[] input = new float[3 * size * size];
        int plane = size * size;
        int[] px = aligned.getRGB(0, 0, size, size, null, 0, size);
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            // OpenCV blobFromImage(..., swapRB=true) → RGB float 0..255
            input[i] = (p >> 16) & 0xFF;
            input[plane + i] = (p >> 8) & 0xFF;
            input[2 * plane + i] = p & 0xFF;
        }
        OnnxTensor tensor = floatTensor(input, new long[]{1, 3, size, size});
        try (OrtSession.Result res = sfaceSession.run(Map.of("data", tensor))) {
            OnnxTensor out = (OnnxTensor) res.get("fc1").orElseThrow();
            FloatBuffer fb = out.getFloatBuffer();
            float[] raw = new float[fb.remaining()];
            fb.get(raw);
            return IdentityStore.normalize(raw);
        } finally {
            tensor.close();
        }
    }

    /** 5 点相似变换 + 双线性采样，对齐到 112×112（与 OpenCV FaceRecognizerSF::alignCrop 一致）。 */
    private static BufferedImage alignFace(BufferedImage src, float[] lms) {
        float[] sx = new float[5], sy = new float[5];
        float smx = 0, smy = 0, dmx = 0, dmy = 0;
        for (int i = 0; i < 5; i++) {
            sx[i] = lms[2 * i];
            sy[i] = lms[2 * i + 1];
            smx += sx[i];
            smy += sy[i];
            dmx += DST_112[i][0];
            dmy += DST_112[i][1];
        }
        smx /= 5; smy /= 5; dmx /= 5; dmy /= 5;
        double denom = 0, na = 0, nb = 0;
        for (int i = 0; i < 5; i++) {
            double sxx = sx[i] - smx, syy = sy[i] - smy;
            double dxx = DST_112[i][0] - dmx, dyy = DST_112[i][1] - dmy;
            denom += sxx * sxx + syy * syy;
            na += dxx * sxx + dyy * syy;
            nb += dyy * sxx - dxx * syy;
        }
        if (denom < 1e-9) return new BufferedImage(112, 112, BufferedImage.TYPE_INT_RGB);
        double a = na / denom;
        double b = nb / denom;
        double tx = dmx - (a * smx - b * smy);
        double ty = dmy - (b * smx + a * smy);
        double det = a * a + b * b;

        int w = src.getWidth(), h = src.getHeight();
        int[] pixels = src.getRGB(0, 0, w, h, null, 0, w);
        BufferedImage out = new BufferedImage(112, 112, BufferedImage.TYPE_INT_RGB);
        int[] outPx = new int[112 * 112];
        for (int oy = 0; oy < 112; oy++) {
            for (int ox = 0; ox < 112; ox++) {
                double dx = ox - tx, dy = oy - ty;
                double x = (a * dx + b * dy) / det;
                double y = (-b * dx + a * dy) / det;
                outPx[oy * 112 + ox] = bilinear(pixels, w, h, (float) x, (float) y);
            }
        }
        out.setRGB(0, 0, 112, 112, outPx, 0, 112);
        return out;
    }

    private static int bilinear(int[] px, int w, int h, float x, float y) {
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
        float fx = x - x0, fy = y - y0;
        int x1 = x0 + 1, y1 = y0 + 1;
        x0 = Math.max(0, Math.min(w - 1, x0));
        x1 = Math.max(0, Math.min(w - 1, x1));
        y0 = Math.max(0, Math.min(h - 1, y0));
        y1 = Math.max(0, Math.min(h - 1, y1));
        int c00 = px[y0 * w + x0], c10 = px[y0 * w + x1];
        int c01 = px[y1 * w + x0], c11 = px[y1 * w + x1];
        int r = blend(c00 >> 16, c10 >> 16, c01 >> 16, c11 >> 16, fx, fy);
        int g = blend(c00 >> 8, c10 >> 8, c01 >> 8, c11 >> 8, fx, fy);
        int b = blend(c00, c10, c01, c11, fx, fy);
        return (0xFF << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    private static int blend(int c00, int c10, int c01, int c11, float fx, float fy) {
        double top = (c00 & 0xFF) * (1 - fx) + (c10 & 0xFF) * fx;
        double bot = (c01 & 0xFF) * (1 - fx) + (c11 & 0xFF) * fx;
        return (int) Math.round(top * (1 - fy) + bot * fy);
    }

    private static OnnxTensor floatTensor(float[] data, long[] shape) throws OrtException {
        FloatBuffer fb = ByteBuffer.allocateDirect(data.length * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(data);
        fb.rewind();
        return OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), fb, shape);
    }

    private static float[] floats(OrtSession.Result res, String name) {
        OnnxTensor t = (OnnxTensor) res.get(name).orElseThrow();
        FloatBuffer fb = t.getFloatBuffer();
        float[] out = new float[fb.remaining()];
        fb.get(out);
        // 释放方式：Result 关闭时统一释放其拥有的 tensor 引用
        return out;
    }

    private static float clamp01(float v) {
        return v < 0 ? 0 : Math.min(v, 1);
    }

    private static byte[] makeFaceThumb(BufferedImage img, FaceBox f) throws IOException {
        int w = img.getWidth(), h = img.getHeight();
        float size = Math.max(f.w(), f.h()) * 1.5f;
        int cx = Math.round(f.x() + f.w() / 2f);
        int cy = Math.round(f.y() + f.h() / 2f);
        int side = Math.max(8, Math.round(size));
        int sx = Math.max(0, Math.min(w - 1, cx - side / 2));
        int sy = Math.max(0, Math.min(h - 1, cy - side / 2));
        int sw = Math.min(side, w - sx);
        int sh = Math.min(side, h - sy);
        BufferedImage sub = img.getSubimage(sx, sy, sw, sh);
        BufferedImage thumb = new BufferedImage(160, 160, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = thumb.createGraphics();
        try {
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, 160, 160);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(sub, 0, 0, 160, 160, null);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(thumb, "jpg", out);
        return out.toByteArray();
    }
}
