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

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/audio")
public class AudioController {
    private final AppSettingsStore settings;
    private final AudioAnalysisService audio;
    private final com.ainvr.web.service.SpeechToTextService speech;

    public AudioController(AppSettingsStore settings, AudioAnalysisService audio,
                           com.ainvr.web.service.SpeechToTextService speech) {
        this.settings = settings;
        this.audio = audio;
        this.speech = speech;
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
        return out;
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
