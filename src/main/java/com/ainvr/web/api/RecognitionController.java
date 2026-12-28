package com.ainvr.web.api;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.RecognitionSettings;
import com.ainvr.web.service.FaceRecognitionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 人员人脸识别配置与模型管理接口（v2.5.0）。
 */
@RestController
@RequestMapping("/api/ai/recognition")
public class RecognitionController {

    private final FaceRecognitionService faceRecognition;
    private final AppSettingsStore settingsStore;

    public RecognitionController(FaceRecognitionService faceRecognition,
                                 AppSettingsStore settingsStore) {
        this.faceRecognition = faceRecognition;
        this.settingsStore = settingsStore;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        return faceRecognition.status();
    }

    public record ConfigRequest(Boolean enabled, Double threshold, Double margin, Integer minFacePx) {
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
        RecognitionSettings next = new RecognitionSettings(
                req == null || req.enabled() == null ? cur.enabled() : req.enabled(),
                req == null || req.threshold() == null ? cur.threshold() : req.threshold(),
                req == null || req.margin() == null ? cur.margin() : req.margin(),
                req == null || req.minFacePx() == null ? cur.minFacePx() : req.minFacePx());
        settingsStore.saveRecognitionSettings(next);
        return faceRecognition.status();
    }

    /** 下载缺失的人脸模型（YuNet + SFace）到数据目录 models/。 */
    @PostMapping("/download-models")
    public Map<String, Object> downloadModels() {
        boolean started = faceRecognition.startModelDownload();
        if (!started && Boolean.TRUE.equals(faceRecognition.status().get("downloading"))) {
            throw ApiException.conflict("人脸识别模型正在下载中，请稍候");
        }
        return faceRecognition.status();
    }
}
