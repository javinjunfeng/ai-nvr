package com.ainvr.web.api;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.RecognitionSettings;
import com.ainvr.web.service.CatRecognitionService;
import com.ainvr.web.service.FaceRecognitionService;
import org.springframework.web.bind.annotation.GetMapping;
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
                                Integer periodicSec) {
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
                req == null || req.periodicSec() == null ? cur.periodicSec() : req.periodicSec());
        settingsStore.saveRecognitionSettings(next);
        return mergedStatus();
    }

    /** 下载缺失的人脸模型（YuNet + SFace）与猫识别模型（NekoNet）。 */
    @PostMapping("/download-models")
    public Map<String, Object> downloadModels() {
        boolean startedFace = faceRecognition.startModelDownload();
        boolean startedCat = catRecognition.startModelDownload();
        Map<String, Object> st = mergedStatus();
        boolean downloading = Boolean.TRUE.equals(st.get("downloading"))
                || Boolean.TRUE.equals(st.get("catDownloading"));
        if (!startedFace && !startedCat && downloading) {
            throw ApiException.conflict("识别模型正在下载中，请稍候");
        }
        return st;
    }

    private Map<String, Object> mergedStatus() {
        Map<String, Object> m = new LinkedHashMap<>(faceRecognition.status());
        m.putAll(catRecognition.status());
        m.put("periodicSec", settingsStore.recognitionSettings().periodicSec());
        return m;
    }
}
