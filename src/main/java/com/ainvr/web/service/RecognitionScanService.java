package com.ainvr.web.service;

import com.ainvr.model.CameraDevice;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import com.ainvr.store.RecognitionSettings;
import com.ainvr.web.api.ApiException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 身份识别触发（v2.5.0 P3）：手动/外部触发扫描 + 定时抽帧识别。
 *
 * <ul>
 *   <li>手动/外部触发：对指定摄像头取全分辨率快照（{@link SnapshotService#capture}）
 *       或直接传入图片，执行目标检测 + 人脸/家猫身份识别，可选写入一条事件；</li>
 *   <li>定时抽帧：{@code RecognitionSettings.periodicSec > 0} 时按周期遍历在线摄像头，
 *       用缓存快照识别，命中身份时写入事件，并按身份冷却去重避免刷屏；默认关闭。</li>
 * </ul>
 */
@Service
public class RecognitionScanService {

    private static final Logger log = LoggerFactory.getLogger(RecognitionScanService.class);
    private static final long TICK_MS = 5_000L;
    private static final long MIN_EVENT_COOLDOWN_MS = 60_000L;

    private final AppSettingsStore settingsStore;
    private final EventStore events;
    private final DeviceCatalog catalog;
    private final SnapshotService snapshots;
    private final AiDetectService aiDetectService;

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "recognition-scan");
                t.setDaemon(true);
                return t;
            });
    private final Map<String, Long> lastEventAt = new ConcurrentHashMap<>();
    private volatile long lastPeriodicRun;
    private volatile boolean stopped;

    public RecognitionScanService(AppSettingsStore settingsStore, EventStore events,
                                  DeviceCatalog catalog, SnapshotService snapshots,
                                  AiDetectService aiDetectService) {
        this.settingsStore = settingsStore;
        this.events = events;
        this.catalog = catalog;
        this.snapshots = snapshots;
        this.aiDetectService = aiDetectService;
    }

    @PostConstruct
    void start() {
        scheduler.scheduleWithFixedDelay(this::periodicTick, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void shutdown() {
        stopped = true;
        scheduler.shutdownNow();
    }

    // ===================== 定时抽帧 =====================

    void periodicTick() {
        try {
            if (stopped) {
                return;
            }
            RecognitionSettings cfg = settingsStore.recognitionSettings();
            if (!cfg.enabled() || cfg.periodicSec() <= 0) {
                return;
            }
            long interval = Math.max(TICK_MS, cfg.periodicSec() * 1000L);
            long now = System.currentTimeMillis();
            if (now - lastPeriodicRun < interval) {
                return;
            }
            lastPeriodicRun = now;
            for (CameraDevice d : catalog.all()) {
                if (stopped) {
                    return;
                }
                if (d == null || !d.online()) {
                    continue;
                }
                try {
                    byte[] jpeg = snapshots.captureCached(d.did());
                    if (jpeg != null && jpeg.length > 0) {
                        scanImage(jpeg, d.did(), d.name(), true, true);
                    }
                } catch (Throwable t) {
                    log.debug("定时识别跳过 {}：{}", d.did(), t.toString());
                }
            }
        } catch (Throwable t) {
            log.debug("定时识别任务异常：{}", t.toString());
        }
    }

    // ===================== 手动 / 外部触发 =====================

    /** 对指定摄像头取一帧并识别。highRes=true 时用全分辨率实时截帧（较慢），否则用缓存帧。 */
    public Map<String, Object> scanDevice(String did, boolean createEvent, boolean highRes) {
        return scanDevice(did, createEvent, highRes, false);
    }

    public Map<String, Object> scanDevice(String did, boolean createEvent, boolean highRes, boolean includeImage) {
        if (did == null || did.isBlank()) {
            throw ApiException.badRequest("请提供摄像头 did");
        }
        CameraDevice d = catalog.findOrRefresh(did.trim());
        if (d == null) {
            throw ApiException.notFound("设备列表中未找到 did=" + did);
        }
        if (!d.online()) {
            throw new ApiException(503, "摄像头当前不在线，无法识别");
        }
        byte[] jpeg = highRes ? snapshots.capture(d.did()) : snapshots.captureCached(d.did());
        if (jpeg == null || jpeg.length == 0) {
            throw new ApiException(503, "未能获取摄像头画面");
        }
        Map<String, Object> result = recognize(jpeg, d.did(), d.name(), createEvent, false, true);
        if (includeImage) {
            result.put("imageBase64", Base64.getEncoder().encodeToString(jpeg));
        }
        return result;
    }

    /** 对外部传入图片做识别（不依赖设备在线）。 */
    public Map<String, Object> scanImage(byte[] jpeg, String did, String deviceName,
                                         boolean createEvent, boolean scheduled) {
        return recognize(jpeg, did, deviceName, createEvent, scheduled, false);
    }

    private Map<String, Object> recognize(byte[] jpeg, String did, String deviceName,
                                          boolean createEvent, boolean scheduled, boolean camera) {
        if (jpeg == null || jpeg.length == 0) {
            throw ApiException.badRequest("图片内容为空");
        }
        String didVal = did == null || did.isBlank() ? "external" : did.trim();
        String nameVal = deviceName == null || deviceName.isBlank() ? didVal : deviceName.trim();
        int width;
        int height;
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(jpeg));
            if (image == null) {
                throw new IOException();
            }
            width = image.getWidth();
            height = image.getHeight();
        } catch (IOException | IllegalArgumentException error) {
            throw camera ? new ApiException(503, "摄像头画面无法解码，请重新截帧")
                    : ApiException.badRequest("图片格式不支持或内容损坏");
        }
        List<Map<String, Object>> detections;
        try {
            detections = new ArrayList<>(aiDetectService.detectAndRecognize(jpeg));
        } catch (ApiException error) {
            throw error;
        } catch (Exception error) {
            log.warn("身份识别失败 did={}：{}", didVal, error.toString());
            throw new ApiException(500, "识别失败，请检查模型是否可用");
        }
        var items = EventIdentities.list(detections);
        String summary = EventIdentities.summary(detections);

        Long eventId = null;
        boolean deduped = false;
        if (createEvent && !detections.isEmpty()) {
            String type = primaryType(detections, items);
            String title;
            if (!summary.isBlank()) {
                title = "识别到 " + summary;
            } else {
                title = switch (type) {
                    case "person" -> "检测到人形";
                    case "vehicle" -> "检测到车辆";
                    case "pet" -> "检测到宠物";
                    default -> "检测到目标";
                };
            }
            if (scheduled) {
                String key = didVal + "|" + type + "|" + summary;
                long now = System.currentTimeMillis();
                long cooldown = Math.max(MIN_EVENT_COOLDOWN_MS,
                        settingsStore.recognitionSettings().periodicSec() * 1000L);
                Long last = lastEventAt.get(key);
                if (last != null && now - last < cooldown) {
                    deduped = true;
                } else {
                    lastEventAt.put(key, now);
                }
            }
            if (!deduped) {
                double score = detectionScore(detections);
                EventStore.AlarmEvent ev = events.add(didVal, nameVal, type, "info", title,
                        score, jpeg, detections);
                eventId = ev.id();
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("did", didVal);
        m.put("deviceName", nameVal);
        m.put("width", width);
        m.put("height", height);
        m.put("detections", detections);
        m.put("identities", EventIdentities.toMaps(items));
        m.put("identityNames", EventIdentities.names(detections));
        m.put("faces", filterDetections(detections, "person"));
        m.put("cats", filterDetections(detections, "pet"));
        m.put("eventId", eventId);
        m.put("deduped", deduped);
        return m;
    }

    private static String primaryType(List<Map<String, Object>> detections,
                                      List<EventIdentities.Item> items) {
        for (EventIdentities.Item it : items) {
            if ("person".equals(it.kind())) {
                return "person";
            }
            if ("cat".equals(it.kind())) {
                return "pet";
            }
        }
        Object t = detections.get(0).get("type");
        return t == null ? "other" : String.valueOf(t);
    }

    private static double detectionScore(List<Map<String, Object>> detections) {
        double max = 0;
        for (Map<String, Object> d : detections) {
            Object s = d.get("score");
            if (s instanceof Number n) {
                max = Math.max(max, n.doubleValue());
            }
        }
        return max;
    }

    private static List<Map<String, Object>> filterDetections(List<Map<String, Object>> detections,
                                                             String type) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> d : detections) {
            if (type.equals(d.get("type"))) {
                out.add(d);
            }
        }
        return out;
    }
}
