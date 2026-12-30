package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.AudioSettings;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * whisper.cpp 的本地适配器状态层。
 *
 * <p>当前版本只负责检查配置和运行前置条件，不在 Web 请求线程内启动外部进程。
 * 未接入执行器时始终返回空转写结果，避免把状态信息误当成字幕。</p>
 */
@Service
public class LocalWhisperSpeechToTextService implements SpeechToTextService {
    private final AppSettingsStore settings;

    public LocalWhisperSpeechToTextService(AppSettingsStore settings) {
        this.settings = settings;
    }

    @Override
    public Map<String, Object> status() {
        AudioSettings cfg = settings.audioSettings();
        Path model;
        try {
            model = cfg.modelPath().isBlank() ? null : Path.of(cfg.modelPath());
        } catch (RuntimeException invalidPath) {
            model = null;
        }
        String executable = System.getProperty("ainvr.whisper.cpp", "whisper-cli").trim();
        boolean modelAvailable = model != null && Files.isRegularFile(model) && Files.isReadable(model);
        boolean executableConfigured = !executable.isBlank();
        boolean ready = cfg.asrEnabled() && modelAvailable && executableConfigured;
        String reason;
        if (!cfg.asrEnabled()) {
            reason = "disabled";
        } else if (!modelAvailable) {
            reason = "model_missing";
        } else if (!executableConfigured) {
            reason = "executor_missing";
        } else {
            reason = "adapter_pending";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", cfg.asrEnabled());
        out.put("ready", false);
        out.put("modelAvailable", modelAvailable);
        out.put("executor", executable);
        out.put("reason", reason);
        out.put("language", cfg.language());
        out.put("cpuThreads", cfg.cpuThreads());
        return out;
    }

    @Override
    public Optional<Transcription> transcribe(short[] pcm16k, String language) {
        // 真实执行器接入前保持空结果，防止生成虚假字幕。
        return Optional.empty();
    }
}
