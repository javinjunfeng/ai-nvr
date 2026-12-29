package com.ainvr.web.api;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.RecognitionSettings;
import com.ainvr.web.service.CatRecognitionService;
import com.ainvr.web.service.FaceRecognitionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 身份识别配置与模型管理接口（v2.5.0）：家庭成员人脸识别 + 家猫个体识别，默认关闭。
 */
@RestController
@RequestMapping("/api/ai/recognition")
public class RecognitionController {

    private final FaceRecognitionService faceRecognition;
    private final CatRecognitionService catRecognition;
    private final AppSettingsStore settingsStore;

    public RecognitionController(FaceRecognitionService faceRecognition,
                                 CatRecognitionService catRecognition,
                                 AppSettingsStore settingsStore) {
        this.faceRecognition = faceRecognition;
        this.catRecognition = catRecognition;
        this.settingsStore = settingsStore;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        return mergedStatus();
    }

    public record ConfigRequest(Boolean enabled, Boolean personEnabled, Boolean catEnabled,
                                Double threshold, Double margin, Integer minFacePx,
                                Double catThreshold, Double catMargin, Integer minCatPx,
                                Integer periodicSec, String yunetUrl, String sfaceUrl,
                                String catModelUrl) {
    }

    @PutMapping("/config")
    public Map<String, Object> update(@RequestBody(required = false) ConfigRequest req) {
        RecognitionSettings cur = settingsStore.recognitionSettings();
        if (req != null && req.threshold() != null
                && (Double.isNaN(req.threshold()) || req.threshold() < 0.30 || req.threshold() > 0.90)) {
            throw ApiException.badRequest("threshold 必须在 0.30 ~ 0.90 之间");
        }
        if (req != null && req.margin() != null
                && (Double.isNaN(req.margin()) || req.margin() < 0.0 || req.margin() > 0.30)) {
            throw ApiException.badRequest("margin 必须在 0.00 ~ 0.30 之间");
        }
        if (req != null && req.minFacePx() != null
                && (req.minFacePx() < 16 || req.minFacePx() > 240)) {
            throw ApiException.badRequest("minFacePx 必须在 16 ~ 240 之间");
        }
        if (req != null && req.catThreshold() != null
                && (Double.isNaN(req.catThreshold()) || req.catThreshold() < 0.30 || req.catThreshold() > 0.95)) {
            throw ApiException.badRequest("catThreshold 必须在 0.30 ~ 0.95 之间");
        }
        if (req != null && req.catMargin() != null
                && (Double.isNaN(req.catMargin()) || req.catMargin() < 0.0 || req.catMargin() > 0.30)) {
            throw ApiException.badRequest("catMargin 必须在 0.00 ~ 0.30 之间");
        }
        if (req != null && req.minCatPx() != null
                && (req.minCatPx() < 16 || req.minCatPx() > 600)) {
            throw ApiException.badRequest("minCatPx 必须在 16 ~ 600 之间");
        }
        if (req != null && req.periodicSec() != null
                && (req.periodicSec() < 0 || req.periodicSec() > 3600)) {
            throw ApiException.badRequest("periodicSec 必须在 0 ~ 3600 秒之间");
        }
        if (req != null) {
            validateModelUrl("yunetUrl", req.yunetUrl());
            validateModelUrl("sfaceUrl", req.sfaceUrl());
            validateModelUrl("catModelUrl", req.catModelUrl());
        }
        RecognitionSettings next = new RecognitionSettings(
                req == null || req.enabled() == null ? cur.enabled() : req.enabled(),
                req == null || req.personEnabled() == null ? cur.personEnabled() : req.personEnabled(),
                req == null || req.catEnabled() == null ? cur.catEnabled() : req.catEnabled(),
                req == null || req.threshold() == null ? cur.threshold() : req.threshold(),
                req == null || req.margin() == null ? cur.margin() : req.margin(),
                req == null || req.minFacePx() == null ? cur.minFacePx() : req.minFacePx(),
                req == null || req.catThreshold() == null ? cur.catThreshold() : req.catThreshold(),
                req == null || req.catMargin() == null ? cur.catMargin() : req.catMargin(),
                req == null || req.minCatPx() == null ? cur.minCatPx() : req.minCatPx(),
                req == null || req.periodicSec() == null ? cur.periodicSec() : req.periodicSec(),
                req == null || req.yunetUrl() == null ? cur.yunetUrl() : req.yunetUrl(),
                req == null || req.sfaceUrl() == null ? cur.sfaceUrl() : req.sfaceUrl(),
                req == null || req.catModelUrl() == null ? cur.catModelUrl() : req.catModelUrl());
        settingsStore.saveRecognitionSettings(next);
        return mergedStatus();
    }

    private static void validateModelUrl(String name, String url) {
        if (url == null || url.isBlank()) {
            return;
        }
        String u = url.trim();
        if (u.length() > 2000) {
            throw ApiException.badRequest(name + " 过长（最多 2000 字符）");
        }
        try {
            java.net.URI uri = java.net.URI.create(u);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("bad");
            }
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(name + " 必须是有效的 http/https 地址");
        }
    }

    public record DownloadRequest(Boolean force) {
    }

    /** 下载缺失的人脸模型（YuNet + SFace）与猫识别模型（NekoNet）；force=true 覆盖重下。 */
    @PostMapping("/download-models")
    public Map<String, Object> downloadModels(@RequestBody(required = false) DownloadRequest req) {
        boolean force = req != null && Boolean.TRUE.equals(req.force());
        boolean startedFace = faceRecognition.startModelDownload(force);
        boolean startedCat = catRecognition.startModelDownload(force);
        Map<String, Object> st = mergedStatus();
        boolean downloading = Boolean.TRUE.equals(st.get("downloading"))
                || Boolean.TRUE.equals(st.get("catDownloading"));
        if (!startedFace && !startedCat && downloading) {
            throw ApiException.conflict("识别模型正在下载中，请稍候");
        }
        return st;
    }

    /** 单独下载指定模型：model = yunet | sface | cat。 */
    @PostMapping("/download-models/{model}")
    public Map<String, Object> downloadModel(@PathVariable String model,
                                             @RequestBody(required = false) DownloadRequest req) {
        boolean force = req != null && Boolean.TRUE.equals(req.force());
        String m = model == null ? "" : model.trim().toLowerCase(java.util.Locale.ROOT);
        boolean started;
        boolean running;
        switch (m) {
            case "yunet" -> {
                started = faceRecognition.startYunetDownload(force);
                running = Boolean.TRUE.equals(faceRecognition.status().get("yunetDownloading"));
            }
            case "sface" -> {
                started = faceRecognition.startSfaceDownload(force);
                running = Boolean.TRUE.equals(faceRecognition.status().get("sfaceDownloading"));
            }
            case "cat", "neko" -> {
                started = catRecognition.startModelDownload(force);
                running = Boolean.TRUE.equals(catRecognition.status().get("catDownloading"));
            }
            default -> throw ApiException.badRequest("model 仅支持 yunet / sface / cat");
        }
        if (!started && running) {
            throw ApiException.conflict("该模型正在下载中，请稍候");
        }
        return mergedStatus();
    }

    private Map<String, Object> mergedStatus() {
        Map<String, Object> m = new LinkedHashMap<>(faceRecognition.status());
        m.putAll(catRecognition.status());
        m.put("periodicSec", settingsStore.recognitionSettings().periodicSec());
        return m;
    }
}
