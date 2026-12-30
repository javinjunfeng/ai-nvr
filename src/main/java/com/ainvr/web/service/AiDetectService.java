package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * v2.1.0 A2 本地 AI 检测：对事件快照做本地推理，把 motion 事件细化为
 * person / vehicle / pet（置信度不足时保持 motion 不变）。
 *
 * <p>模型：SSD-MobileNetV1（ONNX Model Zoo，<strong>MIT 许可</strong>，Apache-2.0 兼容，
 * 已按 aiNVR 合规决策避开 YOLO 原版的 AGPL）。运行时：ONNX Runtime Java（MIT），
 * CPU EP，输入 uint8 NHWC（免归一化），输出已含 NMS。</p>
 *
 * <p>接入方式：以 {@link EventStore#addListener} 追加式监听 motion 新增事件（带快照者），
 * 入单线程队列异步分类，完成后 {@link EventStore#refine} 原位更新事件类型与检测框——
 * 不阻塞事件写入，也绝不抛异常出监听器。运动事件合并（repeat）时快照会被最新帧替换，
 * 通过 {@link EventStore#addMergeListener} 重新入队分类，保证用的是合并后的最新快照。</p>
 *
 * <p>单线程分类，同一事件只保留最新待分类版本，队列达到 {@link #MAX_PENDING} 时跳过新事件。</p>
 */
@Service
public class AiDetectService {

    private static final Logger log = LoggerFactory.getLogger(AiDetectService.class);

    /** 模型输入边长（SSD-MobileNetV1 默认 300x300；模型支持动态尺寸，缩小仅为控算力）。 */
    private static final int INPUT_SIZE = 300;
    /** 单事件最多输出的检测框数。 */
    private static final int MAX_REPORT = 5;
    /** 待分类队列上限：超出后直接放弃（事件仍是 motion，不影响原有功能）。 */
    private static final int MAX_PENDING = 16;

    /**
     * v2.1.1 模型默认下载源：ONNX Model Zoo 官方 GitHub（MIT 许可）。
     * v2.1.1 起模型不再内置进安装包（省 ~28MB），首次启用 AI 检测时按需下载到
     * 数据目录 models/ 下；国内网络不稳时可在设置页换成自定义镜像地址（如 gitee 附件），
     * 或手动把模型文件放到该目录后重启。
     */
    public static final String DEFAULT_MODEL_URL =
            "https://github.com/onnx/models/raw/main/validated/vision/object_detection_segmentation/"
                    + "ssd-mobilenetv1/model/ssd_mobilenet_v1_10.onnx";
    /** 数据目录内的模型文件名（与 classpath 内置名一致，便于手动替换）。 */
    private static final String MODEL_FILE = "ssd_mobilenet_v1_10.onnx";
    /** 下载临时文件后缀，完成后原子改名。 */
    private static final String PART_SUFFIX = ".part";
    /** 完整性粗校验下限：真模型约 28MB，明显小于该值说明下载到的是错误页面。 */
    private static final long MIN_MODEL_BYTES = 10_000_000L;

    /** COCO 类别（TF 1-based）→ aiNVR 事件类型。 */
    private static final Map<Integer, String> CLASS_TO_TYPE = Map.ofEntries(
            Map.entry(1, "person"),
            Map.entry(2, "vehicle"), Map.entry(3, "vehicle"), Map.entry(4, "vehicle"),
            Map.entry(6, "vehicle"), Map.entry(7, "vehicle"), Map.entry(8, "vehicle"), Map.entry(9, "vehicle"),
            Map.entry(16, "pet"), Map.entry(17, "pet"), Map.entry(18, "pet"), Map.entry(19, "pet"),
            Map.entry(20, "pet"), Map.entry(21, "pet"), Map.entry(23, "pet"), Map.entry(24, "pet"));

    /** COCO 类别名（1-based 常用段，仅用于检测框展示）。 */
    private static final Map<Integer, String> CLASS_LABEL = Map.ofEntries(
            Map.entry(1, "person"), Map.entry(2, "bicycle"), Map.entry(3, "car"),
            Map.entry(4, "motorcycle"), Map.entry(6, "bus"), Map.entry(7, "train"),
            Map.entry(8, "truck"), Map.entry(9, "boat"), Map.entry(16, "bird"),
            Map.entry(17, "cat"), Map.entry(18, "dog"), Map.entry(19, "horse"),
            Map.entry(20, "sheep"), Map.entry(21, "cow"), Map.entry(23, "bear"), Map.entry(24, "zebra"));

    private final AppSettingsStore settingsStore;
    private final EventStore events;
    private final FaceRecognitionService faceRecognition;
    private final CatRecognitionService catRecognition;
    private final SnapshotService snapshots;

    private final Object sessionLock = new Object();
    private volatile OrtSession session;
    private volatile OrtEnvironment env;
    /** 模型加载失败标志：加载失败后不再反复尝试（下次重启再试），避免每事件刷错误日志。 */
    private volatile boolean modelUnavailable;
    private final Map<Long, Integer> pendingVersions = new HashMap<>();
    private final ThreadPoolExecutor worker;
    private volatile boolean stopped;

    /* v2.1.1 模型按需下载状态（volatile 字段而非锁对象，status() 高频读取不阻塞） */
    private volatile boolean downloadInProgress;
    private volatile String downloadState = "idle"; // idle | downloading | ok | error
    private volatile long dlReceived;
    private volatile long dlTotal;
    private volatile String dlError;

    @Autowired
    public AiDetectService(AppSettingsStore settingsStore, EventStore events,
                           FaceRecognitionService faceRecognition,
                           CatRecognitionService catRecognition,
                           SnapshotService snapshots) {
        this.settingsStore = settingsStore;
        this.events = events;
        this.faceRecognition = faceRecognition;
        this.catRecognition = catRecognition;
        this.snapshots = snapshots;
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "ai-detect");
            t.setDaemon(true);
            return t;
        };
        this.worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(MAX_PENDING), tf);
    }

    /** 兼容旧测试/调用：不接身份识别。 */
    public AiDetectService(AppSettingsStore settingsStore, EventStore events) {
        this(settingsStore, events, null, null, null);
    }

    public AiDetectService(AppSettingsStore settingsStore, EventStore events,
                           FaceRecognitionService faceRecognition,
                           CatRecognitionService catRecognition) {
        this(settingsStore, events, faceRecognition, catRecognition, null);
    }

    @PostConstruct
    void register() {
        events.addListener(this::onEvent);
        // 运动合并会替换为最新快照，需对合并事件重新执行分类/识别
        events.addMergeListener(this::onEvent);
        log.info("本地 AI 检测已接入（SSD-MobileNetV1，事件快照分类）");
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        stopped = true;
        worker.shutdown();
        worker.awaitTermination(5, TimeUnit.SECONDS);
        synchronized (sessionLock) {
            if (session != null) {
                try {
                    session.close();
                } catch (ai.onnxruntime.OrtException e) {
                    log.warn("AI 会话关闭失败：{}", e.toString());
                }
                session = null;
            }
        }
    }

    /** 新增事件入口：只对带快照的 motion 事件分类；任何异常吞掉。 */
    void onEvent(EventStore.AlarmEvent e) {
        try {
            if (stopped || e == null || !"motion".equals(e.type())
                    || e.snapshot() == null || e.snapshot().isEmpty()) {
                return;
            }
            if (!canClassify()) {
                return;
            }
            long eventId = e.id();
            synchronized (pendingVersions) {
                if (pendingVersions.containsKey(eventId)) {
                    pendingVersions.put(eventId, e.repeat());
                    return;
                }
                worker.execute(() -> classifyAndRefine(eventId));
                pendingVersions.put(eventId, e.repeat());
            }
        } catch (RejectedExecutionException ignore) {
            log.debug("AI 队列已满或已关闭，跳过事件 {}", e.id());
        } catch (RuntimeException ex) {
            log.warn("AI 分类调度失败 eventId={}: {}", e == null ? -1 : e.id(), ex.toString());
        }
    }

    private boolean canClassify() {
        return (!modelUnavailable && settingsStore.aiSettings().enabled())
                || (faceRecognition != null && settingsStore.recognitionSettings().personRecognitionEnabled());
    }

    private boolean isCurrentMotion(long eventId, int repeat) {
        return events.find(eventId)
                .filter(event -> event.repeat() == repeat && "motion".equals(event.type()))
                .isPresent();
    }

    /** 工作线程：读快照 → 推理 → 精化事件类型。 */
    private void classifyAndRefine(long eventId) {
        int repeat;
        synchronized (pendingVersions) {
            repeat = pendingVersions.remove(eventId);
        }
        try {
            if (!canClassify() || !isCurrentMotion(eventId, repeat)) {
                return;
            }
            byte[] jpeg = events.snapshot(eventId);
            if (jpeg == null || jpeg.length == 0 || !isCurrentMotion(eventId, repeat)) {
                return;
            }
            List<Map<String, Object>> detections = new ArrayList<>(detect(jpeg));
            if (!isCurrentMotion(eventId, repeat)) {
                return;
            }
            applyIdentities(jpeg, detections);
            HighResolutionResult highResolution = retryIdentityAtHighResolution(eventId, repeat, detections);
            if (highResolution != null) {
                jpeg = highResolution.jpeg();
                detections = highResolution.detections();
            }
            if (detections.isEmpty()) {
                return;
            }
            String best = detections.get(0).get("type") instanceof String type ? type : "other";
            if (events.refineIfCurrent(eventId, repeat, best, detections).isPresent()) {
                log.info("AI 精化事件 {} -> {} ({} 个目标)", eventId, best, detections.size());
            }
        } catch (Exception ex) {
            log.warn("AI 分类失败 eventId={}: {}", eventId, ex.toString());
        }
    }

    private HighResolutionResult retryIdentityAtHighResolution(long eventId, int repeat,
                                                               List<Map<String, Object>> current) {
        if (snapshots == null || faceRecognition == null
                || !settingsStore.recognitionSettings().personRecognitionEnabled()) {
            return null;
        }
        boolean knownAlreadyDetected = current.stream()
                .anyMatch(item -> Boolean.TRUE.equals(item.get("known"))
                        || (item.get("identityId") instanceof String id && !id.isBlank()));
        if (knownAlreadyDetected) {
            return null;
        }
        EventStore.AlarmEvent event = events.find(eventId).orElse(null);
        if (event == null || event.did() == null || event.did().isBlank()
                || !isCurrentMotion(eventId, repeat)) {
            return null;
        }
        try {
            byte[] highRes = snapshots.capture(event.did());
            if (highRes == null || highRes.length == 0 || !isCurrentMotion(eventId, repeat)) {
                return null;
            }
            List<Map<String, Object>> retried = new ArrayList<>(detectAndRecognize(highRes));
            if (retried.isEmpty()) {
                return null;
            }
            // 整帧检测后仍没有已知身份时，按人员框裁出小区域放大再识别，
            // 解决 4K 画面整体缩放后远景小脸只剩几像素的问题。
            for (Map<String, Object> detection : retried) {
                if (!"person".equals(detection.get("type"))) {
                    continue;
                }
                if (Boolean.TRUE.equals(detection.get("known"))
                        || (detection.get("identityId") instanceof String id && !id.isBlank())) {
                    break;
                }
                float[] box = boxOf(detection);
                if (box == null) {
                    continue;
                }
                FaceRecognitionService.FaceMatch regionMatch =
                        faceRecognition.recognizeRegion(highRes, box);
                if (regionMatch != null && regionMatch.known()) {
                    putIdentity(detection, regionMatch);
                }
            }
            boolean knownFaceDetected = retried.stream()
                    .anyMatch(item -> Boolean.TRUE.equals(item.get("known"))
                            || (item.get("identityId") instanceof String id && !id.isBlank()));
            return knownFaceDetected ? new HighResolutionResult(highRes, retried) : null;
        } catch (Throwable error) {
            log.debug("高分辨率人脸识别重试跳过 eventId={}：{}", eventId, error.toString());
            return null;
        }
    }

    private record HighResolutionResult(byte[] jpeg, List<Map<String, Object>> detections) {
    }

    /** 在粗检测结果上叠加人脸/家猫身份（遵守识别子开关；模型缺失时跳过）。 */
    private void applyIdentities(byte[] jpeg, List<Map<String, Object>> detections) {
        var recCfg = settingsStore.recognitionSettings();
        if (faceRecognition != null && recCfg.personRecognitionEnabled()) {
            try {
                mergeFaces(detections, faceRecognition.recognize(jpeg), true);
            } catch (Throwable t) {
                log.debug("人脸身份识别跳过：{}", t.toString());
            }
        }
        if (catRecognition != null && recCfg.catRecognitionEnabled()) {
            try {
                List<float[]> catBoxes = new ArrayList<>();
                for (Map<String, Object> d : detections) {
                    if ("pet".equals(d.get("type")) && "cat".equals(d.get("label"))) {
                        float[] box = boxOf(d);
                        if (box != null) {
                            catBoxes.add(box);
                        }
                    }
                }
                if (!catBoxes.isEmpty()) {
                    mergeCats(detections, catRecognition.recognize(jpeg, catBoxes));
                }
            } catch (Throwable t) {
                log.debug("猫身份识别跳过：{}", t.toString());
            }
        }
    }

    /**
     * 检测 + 身份识别（人脸/家猫），无视 AI 粗分类总开关，仅要求模型可用；
     * 供手动/定时/外部触发扫描接口使用。
     */
    public List<Map<String, Object>> detectAndRecognize(byte[] jpeg)
            throws IOException, ai.onnxruntime.OrtException {
        if (jpeg == null || jpeg.length == 0) {
            return List.of();
        }
        View v = detectObjectsInternal(jpeg);
        List<Map<String, Object>> detections = new ArrayList<>(v.detections);
        applyIdentities(jpeg, detections);
        return detections;
    }

    void identifyPresence(byte[] jpeg, List<Map<String, Object>> people) {
        if (faceRecognition != null && settingsStore.recognitionSettings().personRecognitionEnabled()) {
            mergeFaces(people, faceRecognition.recognize(jpeg), false);
        }
    }

    private record FacePosition(FaceRecognitionService.FaceMatch face, float top, float left,
                                float bottom, float right) {
        static FacePosition from(FaceRecognitionService.FaceMatch face) {
            if (face == null || face.imageH() <= 0 || face.imageW() <= 0
                    || !(face.w() > 0 && face.h() > 0 && face.faceScore() > 0)) {
                return null;
            }
            float top = clamp01(face.y() / face.imageH());
            float left = clamp01(face.x() / face.imageW());
            float bottom = clamp01((face.y() + face.h()) / face.imageH());
            float right = clamp01((face.x() + face.w()) / face.imageW());
            return top < bottom && left < right ? new FacePosition(face, top, left, bottom, right) : null;
        }

        boolean inside(float[] person) {
            float centerX = (left + right) / 2;
            float centerY = (top + bottom) / 2;
            if (person == null || centerX < person[1] || centerX > person[3]
                    || centerY < person[0] || centerY > person[2]) {
                return false;
            }
            float width = Math.min(right, person[3]) - Math.max(left, person[1]);
            float height = Math.min(bottom, person[2]) - Math.max(top, person[0]);
            return width * height >= 0.7 * (right - left) * (bottom - top);
        }
    }

    static void mergeFaces(List<Map<String, Object>> detections,
                           List<FaceRecognitionService.FaceMatch> faces, boolean includeUnmatched) {
        if (faces == null || faces.isEmpty() || detections == null) {
            return;
        }
        var people = detections.stream().filter(detection -> "person".equals(detection.get("type")))
                .filter(detection -> detection.get("identityId") == null).toList();
        var boxes = people.stream().map(AiDetectService::boxOf).toList();
        var positions = faces.stream().map(FacePosition::from).filter(java.util.Objects::nonNull).toList();
        int[] faceCounts = new int[people.size()];
        int[] personCounts = new int[positions.size()];
        int[] targets = new int[positions.size()];
        for (int index = 0; index < positions.size(); index++) {
            for (int person = 0; person < boxes.size(); person++) {
                if (positions.get(index).inside(boxes.get(person))) {
                    targets[index] = person;
                    faceCounts[person]++;
                    personCounts[index]++;
                }
            }
        }
        for (int index = 0; index < positions.size(); index++) {
            FacePosition position = positions.get(index);
            if (personCounts[index] == 1 && faceCounts[targets[index]] == 1) {
                putIdentity(people.get(targets[index]), position.face());
            } else if (includeUnmatched) {
                Map<String, Object> standalone = new LinkedHashMap<>();
                standalone.put("label", "face");
                standalone.put("type", "person");
                standalone.put("score", round3(position.face().faceScore()));
                standalone.put("box", List.of(round4(position.top()), round4(position.left()),
                        round4(position.bottom()), round4(position.right())));
                putIdentity(standalone, position.face());
                detections.add(standalone);
            }
        }
    }

    private static void putIdentity(Map<String, Object> d, FaceRecognitionService.FaceMatch f) {
        d.put("identityId", f.known() ? f.identityId() : "");
        d.put("identityName", f.known() ? f.identityName() : "陌生人");
        d.put("identityKind", "person");
        d.put("known", f.known());
        d.put("identityScore", round3(f.matchScore()));
        d.put("identitySecondScore", round3(f.secondScore()));
        d.put("faceScore", round3(f.faceScore()));
    }

    private static float[] boxOf(Map<String, Object> d) {
        Object boxObj = d.get("box");
        if (!(boxObj instanceof List<?> box) || box.size() != 4) {
            return null;
        }
        try {
            return new float[]{
                    ((Number) box.get(0)).floatValue(), ((Number) box.get(1)).floatValue(),
                    ((Number) box.get(2)).floatValue(), ((Number) box.get(3)).floatValue()};
        } catch (RuntimeException e) {
            return null;
        }
    }

    static void mergeCats(List<Map<String, Object>> detections,
                          List<CatRecognitionService.CatMatch> matches) {
        if (matches == null || matches.isEmpty() || detections == null) {
            return;
        }
        for (var match : matches) {
            for (var detection : detections) {
                if (!"pet".equals(detection.get("type")) || !"cat".equals(detection.get("label"))
                        || detection.get("identityId") != null) {
                    continue;
                }
                float[] box = boxOf(detection);
                if (box == null || clamp01(box[0]) != match.top() || clamp01(box[1]) != match.left()
                        || clamp01(box[2]) != match.bottom() || clamp01(box[3]) != match.right()) {
                    continue;
                }
                detection.put("identityId", match.known() ? match.identityId() : "");
                detection.put("identityName", match.known() ? match.identityName() : "未知猫");
                detection.put("identityKind", "cat");
                detection.put("known", match.known());
                detection.put("identityScore", round3(match.matchScore()));
                detection.put("identitySecondScore", round3(match.secondScore()));
                break;
            }
        }
    }

    private static float clamp01(float v) {
        return v < 0 ? 0 : Math.min(v, 1);
    }

    /**
     * 同步检测（测试与未来接口直调）。返回按分数降序的检测框（最多 {@link #MAX_REPORT} 个），
     * 每项：{label, type, score, box:[top,left,bottom,right](归一化)}。
     */
    public List<Map<String, Object>> detect(byte[] jpeg) throws IOException, ai.onnxruntime.OrtException {
        AppSettingsStore.AiSettings cfg = settingsStore.aiSettings();
        if (!cfg.enabled() || jpeg == null || jpeg.length == 0) {
            return List.of();
        }
        return detectObjects(jpeg);
    }

    /**
     * 同步执行粗目标检测（无视 AI 检测总开关，仅要求模型可用）：供身份注册/识别与外部调用
     * 在没有开启粗分类时仍能从图片中定位人/猫框。
     */
    public List<Map<String, Object>> detectObjects(byte[] jpeg)
            throws IOException, ai.onnxruntime.OrtException {
        if (jpeg == null || jpeg.length == 0) {
            return List.of();
        }
        View v = detectObjectsInternal(jpeg);
        return v.detections;
    }

    private record View(List<Map<String, Object>> detections, int width, int height) {
    }

    private View detectObjectsInternal(byte[] jpeg) throws IOException, ai.onnxruntime.OrtException {
        AppSettingsStore.AiSettings cfg = settingsStore.aiSettings();
        OrtSession s = session();
        if (s == null) {
            return new View(List.of(), 0, 0);
        }
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(jpeg));
        if (img == null) {
            return new View(List.of(), 0, 0);
        }
        BufferedImage resized = resize(img, INPUT_SIZE, INPUT_SIZE);
        float minScore = (float) cfg.minScore();
        List<Map<String, Object>> out = new ArrayList<>();
        try (OnnxTensor input = toTensor(resized);
             OrtSession.Result res = s.run(Map.of("image_tensor:0", input))) {
            // 模型输出（按模型卡顺序，这里按名取，稳定）：num_detections / boxes / scores / classes
            float numDet = ((OnnxTensor) res.get("num_detections:0").orElseThrow()).getFloatBuffer().get(0);
            float[] boxes = toArray((OnnxTensor) res.get("detection_boxes:0").orElseThrow());
            float[] scores = toArray((OnnxTensor) res.get("detection_scores:0").orElseThrow());
            float[] classes = toArray((OnnxTensor) res.get("detection_classes:0").orElseThrow());
            int n = Math.min((int) numDet, scores.length);
            for (int i = 0; i < n; i++) {
                float score = scores[i];
                if (score < minScore) {
                    break; // 输出按分数降序
                }
                int cls = Math.round(classes[i]);
                String type = CLASS_TO_TYPE.get(cls);
                if (type == null) {
                    continue; // 只关注人/车/宠物
                }
                int b = i * 4;
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("label", CLASS_LABEL.getOrDefault(cls, "c" + cls));
                d.put("type", type);
                d.put("score", Math.round(score * 1000) / 1000.0);
                d.put("box", List.of(round4(boxes[b]), round4(boxes[b + 1]),
                        round4(boxes[b + 2]), round4(boxes[b + 3])));
                out.add(d);
                if (out.size() >= MAX_REPORT) {
                    break;
                }
            }
        }
        out.sort((a, b) -> Double.compare((Double) b.get("score"), (Double) a.get("score")));
        return new View(out, img.getWidth(), img.getHeight());
    }

    boolean modelReady() {
        return !downloadInProgress && !modelUnavailable
                && (session != null || Files.isRegularFile(dataDirModelPath()) || classpathModelAvailable());
    }

    /** 服务状态（设置页展示）：enabled/minScore/模型状态/下载进度/队列长度。 */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        AppSettingsStore.AiSettings cfg = settingsStore.aiSettings();
        m.put("enabled", cfg.enabled());
        m.put("minScore", cfg.minScore());
        Path modelPath = dataDirModelPath();
        boolean fileReady = Files.isRegularFile(modelPath);
        boolean bundled = classpathModelAvailable();
        String state;
        if (downloadInProgress) {
            state = "downloading";
        } else if (fileReady || bundled) {
            state = modelUnavailable ? "error" : "ready";
        } else {
            state = "missing";
        }
        m.put("modelState", state);
        // 兼容 v2.1.0 前端字段语义：模型文件在（或可从内置读）即视为可用
        m.put("modelAvailable", "ready".equals(state));
        m.put("modelBundled", bundled);
        m.put("modelPath", modelPath.toString());
        if (fileReady) {
            try {
                m.put("modelBytes", Files.size(modelPath));
            } catch (IOException ignore) {
                // 读取大小失败不影响状态展示
            }
        }
        m.put("modelUrl", effectiveModelUrl());
        m.put("defaultModelUrl", DEFAULT_MODEL_URL);
        if (downloadInProgress) {
            m.put("downloadReceived", dlReceived);
            m.put("downloadTotal", dlTotal);
            m.put("downloadProgress", dlTotal > 0
                    ? Math.min(100, Math.round(dlReceived * 100.0 / dlTotal)) : -1);
        }
        if (dlError != null) {
            m.put("downloadError", dlError);
        }
        m.put("pending", worker.getQueue().size());
        return m;
    }

    /* ===================== v2.1.1 模型按需下载 ===================== */

    /** 数据目录内的模型文件路径：{@code <DataDir>/models/ssd_mobilenet_v1_10.onnx}。 */
    private static Path dataDirModelPath() {
        return com.ainvr.store.DataDir.get().resolve("models").resolve(MODEL_FILE);
    }

    private static boolean classpathModelAvailable() {
        try (InputStream in = AiDetectService.class.getResourceAsStream("/models/" + MODEL_FILE)) {
            return in != null;
        } catch (IOException e) {
            return false;
        }
    }

    /** 生效的下载地址：请求覆盖 > 设置保存值 > 内置默认。 */
    private String effectiveModelUrl() {
        if (settingsStore.aiModelUrl() != null && !settingsStore.aiModelUrl().isBlank()) {
            return settingsStore.aiModelUrl().trim();
        }
        return DEFAULT_MODEL_URL;
    }

    /**
     * 触发后台下载模型到数据目录（重复调用在下载中时直接拒绝，返回 false）。
     * 下载成功后自动重置「模型不可用」标记并丢弃旧会话，下一次分类即用新模型。
     *
     * @param urlOverride 本次下载使用的地址；null/空白=按生效地址
     * @return 是否成功启动下载（false=已在下载中）
     */
    public synchronized boolean startModelDownload(String urlOverride) {
        if (downloadInProgress) {
            return false;
        }
        String url = urlOverride != null && !urlOverride.isBlank()
                ? urlOverride.trim() : effectiveModelUrl();
        downloadInProgress = true;
        downloadState = "downloading";
        dlReceived = 0;
        dlTotal = 0;
        dlError = null;
        Thread t = new Thread(() -> runDownload(url), "ai-model-download");
        t.setDaemon(true);
        t.start();
        log.info("开始下载 AI 模型：{}", url);
        return true;
    }

    /** 下载执行体：HTTP GET → .part 临时文件 → 原子改名 → 重置会话。任何失败都记录到状态。 */
    private void runDownload(String url) {
        Path dir = dataDirModelPath().getParent();
        Path tmp = dir.resolve(MODEL_FILE + PART_SUFFIX);
        Path dst = dataDirModelPath();
        try {
            Files.createDirectories(dir);
            java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                    .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                    .connectTimeout(java.time.Duration.ofSeconds(20))
                    .build();
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create(url))
                    .timeout(java.time.Duration.ofMinutes(15))
                    .header("User-Agent", "aiNVR/" + "2.1")
                    .GET().build();
            java.net.http.HttpResponse<InputStream> resp =
                    client.send(req, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() / 100 != 2) {
                throw new IOException("HTTP " + resp.statusCode()
                        + "（地址不可用或需镜像，可在设置页更换下载地址）");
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
                throw new IOException("下载内容仅 " + received + " 字节，不是有效的模型文件"
                        + "（可能返回了错误页面，请检查下载地址）");
            }
            Files.move(tmp, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            modelUnavailable = false;
            synchronized (sessionLock) {
                if (session != null) {
                    try {
                        session.close();
                    } catch (ai.onnxruntime.OrtException e) {
                        log.debug("旧 AI 会话关闭失败（将随 GC 回收）：{}", e.toString());
                    }
                    session = null;
                }
            }
            downloadState = "ok";
            log.info("AI 模型下载完成：{}（{} KB）", dst, received / 1024);
        } catch (Exception e) {
            downloadState = "error";
            dlError = e.toString();
            log.warn("AI 模型下载失败：{}", e.toString());
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignore) {
                // 临时文件清理失败不影响错误上报
            }
        } finally {
            downloadInProgress = false;
        }
    }

    /* ===================== 内部 ===================== */

    /** 惰性加载模型；数据目录 models/ssd_mobilenet_v1_10.onnx 优先（便于换模型），回落 classpath 内置。 */
    private OrtSession session() {
        OrtSession s = session;
        if (s != null) {
            return s;
        }
        if (modelUnavailable) {
            return null;
        }
        synchronized (sessionLock) {
            if (session != null) {
                return session;
            }
            try {
                byte[] modelBytes = loadModelBytes();
                if (env == null) {
                    env = OrtEnvironment.getEnvironment();
                }
                session = env.createSession(modelBytes, new OrtSession.SessionOptions());
                log.info("AI 模型已加载（SSD-MobileNetV1，{} KB）", modelBytes.length / 1024);
                return session;
            } catch (Throwable t) {
                modelUnavailable = true;
                log.error("AI 模型加载失败，本地检测停用（重启应用重试）：{}", t.toString());
                return null;
            }
        }
    }

    private byte[] loadModelBytes() throws IOException {
        Path custom = dataDirModelPath();
        if (Files.isRegularFile(custom)) {
            return Files.readAllBytes(custom);
        }
        try (InputStream in = AiDetectService.class.getResourceAsStream("/models/" + MODEL_FILE)) {
            if (in == null) {
                throw new IOException("内置模型缺失（v2.1.1 起模型改为按需下载，请在设置页下载）");
            }
            return in.readAllBytes();
        }
    }

    /** 缩放到输入尺寸（直接拉伸，SSD 对纵横比不敏感；相机快照通常已是 16:9）。 */
    private static BufferedImage resize(BufferedImage src, int w, int h) {
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return dst;
    }

    /** HWC uint8 → OnnxTensor，形状 [1,h,w,3]。 */
    private static OnnxTensor toTensor(BufferedImage img) throws ai.onnxruntime.OrtException {
        int h = img.getHeight(), w = img.getWidth();
        int[] pixels = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        ByteBuffer buf = ByteBuffer.allocateDirect(h * w * 3).order(ByteOrder.nativeOrder());
        for (int pixel : pixels) {
            buf.put((byte) (pixel >> 16));
            buf.put((byte) (pixel >> 8));
            buf.put((byte) pixel);
        }
        buf.flip();
        return OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), buf, new long[]{1, h, w, 3},
                ai.onnxruntime.OnnxJavaType.UINT8);
    }

    /** 统一按 FloatBuffer 平铺读取（num/boxes/scores/classes 全为 float32，维度各异）。 */
    private static float[] toArray(OnnxTensor t) {
        java.nio.FloatBuffer fb = t.getFloatBuffer();
        float[] out = new float[fb.remaining()];
        fb.get(out);
        return out;
    }

    private static double round4(double v) {
        return Math.round(v * 10000) / 10000.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
