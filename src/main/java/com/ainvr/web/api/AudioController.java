package com.ainvr.web.api;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.AudioSettings;
import com.ainvr.web.service.AudioAnalysisService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/audio")
public class AudioController {
    private final AppSettingsStore settings;
    private final AudioAnalysisService audio;
    private final com.ainvr.web.service.SpeechToTextService speech;
    private final com.ainvr.web.service.AudioModelService models;
    private final com.ainvr.web.service.SubtitleTranslationService translation;

    public AudioController(AppSettingsStore settings, AudioAnalysisService audio,
                           com.ainvr.web.service.SpeechToTextService speech) {
        this(settings, audio, speech, new com.ainvr.web.service.AudioModelService(settings), null);
    }

    @Autowired
    public AudioController(AppSettingsStore settings, AudioAnalysisService audio,
                           com.ainvr.web.service.SpeechToTextService speech,
                           com.ainvr.web.service.AudioModelService models,
                           com.ainvr.web.service.SubtitleTranslationService translation) {
        this.settings = settings;
        this.audio = audio;
        this.speech = speech;
        this.models = models;
        this.translation = translation;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        AudioSettings s = settings.audioSettings();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", s.enabled());
        out.put("babyCryEnabled", s.babyCryEnabled());
        out.put("catMeowEnabled", s.catMeowEnabled());
        out.put("asrEnabled", s.asrEnabled());
        out.put("threshold", s.threshold());
        out.put("cooldownSec", s.cooldownSec());
        out.put("retentionDays", s.retentionDays());
        out.put("language", s.language());
        out.put("modelPath", s.modelPath());
        out.put("cpuThreads", s.cpuThreads());
        out.put("status", audio.status());
        out.put("asrStatus", speech.status());
        out.put("models", models.status());
        return out;
    }

    @GetMapping("/models")
    public Map<String, Object> models() {
        return models.status();
    }

    @GetMapping("/models/status")
    public Map<String, Object> modelStatus(@RequestParam String kind) {
        try {
            return models.modelStatus(kind);
        } catch (IllegalArgumentException error) {
            throw ApiException.badRequest(error.getMessage());
        }
    }

    @org.springframework.web.bind.annotation.PostMapping("/models/download")
    public Map<String, Object> downloadModel(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> input = body == null ? Map.of() : body;
        String kind = input.get("kind") == null ? "classifier" : String.valueOf(input.get("kind"));
        String url = input.get("url") == null ? null : String.valueOf(input.get("url"));
        if (input.containsKey("url") && (url == null || url.isBlank())) {
            try {
                if ("asr".equalsIgnoreCase(kind)) settings.saveAudioAsrModelUrl(null);
                else if ("classifier".equalsIgnoreCase(kind)) settings.saveAudioClassifierModelUrl(null);
            } catch (IllegalArgumentException error) {
                throw ApiException.badRequest(error.getMessage());
            }
        }
        boolean started;
        try {
            started = models.startDownload(kind, url);
        } catch (IllegalArgumentException error) {
            throw ApiException.badRequest(error.getMessage());
        }
        if (!started) throw ApiException.conflict("该音频模型正在下载中，请稍候");
        return Map.of("ok", true, "model", models.modelStatus(kind));
    }

    @PutMapping("/config")
    public Map<String, Object> save(@RequestBody(required = false) Map<String, Object> body) {
        AudioSettings d = settings.audioSettings();
        Map<String, Object> m = body == null ? Map.of() : body;
        AudioSettings s = new AudioSettings(
                bool(m, "enabled", d.enabled()), bool(m, "babyCryEnabled", d.babyCryEnabled()),
                bool(m, "catMeowEnabled", d.catMeowEnabled()), bool(m, "asrEnabled", d.asrEnabled()),
                number(m, "threshold", d.threshold()), integer(m, "cooldownSec", d.cooldownSec()),
                integer(m, "retentionDays", d.retentionDays()), text(m, "language", d.language()),
                text(m, "modelPath", d.modelPath()), integer(m, "cpuThreads", d.cpuThreads()));
        settings.saveAudioSettings(s);
        audio.syncSubscriptions();
        return config();
    }

    @GetMapping("/events")
    public Map<String, Object> events(@RequestParam(required = false) String did,
                                      @RequestParam(required = false) String type,
                                      @RequestParam(defaultValue = "0") long from,
                                      @RequestParam(defaultValue = "0") long to) {
        return Map.of("items", audio.events(did, type, from, to));
    }

    @GetMapping("/asr/status")
    public Map<String, Object> asrStatus() {
        return speech.status();
    }

    @GetMapping("/translation")
    public Map<String, Object> translation() {
        return translation == null ? Map.of("enabled", false) : translation.status();
    }

    @PutMapping("/translation")
    public Map<String, Object> saveTranslation(@RequestBody(required = false) Map<String, Object> body) {
        if (translation == null) {
            throw ApiException.badRequest("本地翻译服务未装配");
        }
        Map<String, Object> m = body == null ? Map.of() : body;
        String apiKey = text(m, "apiKey", "");
        if (apiKey.isBlank()) {
            apiKey = settings.subtitleTranslationApiKey();
        }
        try {
            return translation.save(
                    bool(m, "enabled", false),
                    text(m, "url", ""),
                    text(m, "model", ""),
                    apiKey,
                    text(m, "prompt", ""));
        } catch (IllegalArgumentException error) {
            throw ApiException.badRequest(error.getMessage());
        }
    }

    private static boolean bool(Map<String, Object> m, String key, boolean fallback) {
        Object value = m.get(key); return value instanceof Boolean b ? b : fallback;
    }
    private static int integer(Map<String, Object> m, String key, int fallback) {
        Object value = m.get(key); return value instanceof Number n ? n.intValue() : fallback;
    }
    private static double number(Map<String, Object> m, String key, double fallback) {
        Object value = m.get(key); return value instanceof Number n ? n.doubleValue() : fallback;
    }
    private static String text(Map<String, Object> m, String key, String fallback) {
        Object value = m.get(key); return value == null ? fallback : String.valueOf(value);
    }
}
