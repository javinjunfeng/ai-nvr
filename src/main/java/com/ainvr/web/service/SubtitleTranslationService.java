package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地翻译模型适配器：通过 OpenAI 兼容的 Chat Completions 接口
 * （Ollama / LM Studio / vLLM 等）把方言字幕转换为普通话简体中文。
 * 未启用或请求失败时返回原文，绝不影响字幕主链路。
 */
@Service
public class SubtitleTranslationService {
    private static final Logger log = LoggerFactory.getLogger(SubtitleTranslationService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final AppSettingsStore settings;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final AtomicLong invokeCount = new AtomicLong();
    private final AtomicLong successCount = new AtomicLong();
    private volatile long lastDurationMs;
    private volatile long lastSuccessAt;
    private volatile String lastError = "";

    public SubtitleTranslationService(AppSettingsStore settings) {
        this.settings = settings;
    }

    public Map<String, Object> config() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", settings.subtitleTranslationEnabled());
        out.put("url", settings.subtitleTranslationUrl());
        out.put("model", settings.subtitleTranslationModel());
        out.put("apiKeySet", !settings.subtitleTranslationApiKey().isBlank());
        out.put("prompt", settings.subtitleTranslationPrompt());
        return out;
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>(config());
        out.put("invokeCount", invokeCount.get());
        out.put("successCount", successCount.get());
        out.put("lastDurationMs", lastDurationMs);
        out.put("lastSuccessAt", lastSuccessAt);
        out.put("lastError", lastError);
        return out;
    }

    public synchronized Map<String, Object> save(boolean enabled, String url, String model,
                                                 String apiKey, String prompt) {
        String value = url == null ? "" : url.trim();
        if (enabled && !value.isEmpty()) {
            try {
                URI uri = URI.create(value);
                if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme())
                        || "https".equalsIgnoreCase(uri.getScheme()))) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("翻译服务地址需为有效的 http/https 地址");
            }
        }
        settings.saveSubtitleTranslation(enabled, url, model, apiKey, prompt);
        return config();
    }

    /**
     * 调用本地翻译模型；失败时返回原文（字幕链路不因翻译失败而中断）。
     */
    public String translate(String text) {
        if (text == null || text.isBlank() || !settings.subtitleTranslationEnabled()) {
            return text;
        }
        String url = settings.subtitleTranslationUrl();
        if (url == null || url.isBlank()) {
            return text;
        }
        long started = System.currentTimeMillis();
        invokeCount.incrementAndGet();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", settings.subtitleTranslationModel());
            body.put("temperature", 0.1);
            body.put("stream", false);
            body.put("messages", List.of(
                    Map.of("role", "system", "content", settings.subtitleTranslationPrompt()),
                    Map.of("role", "user", "content", text)));
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
            String key = settings.subtitleTranslationApiKey();
            if (key != null && !key.isBlank()) {
                builder.header("Authorization", "Bearer " + key);
            }
            HttpResponse<String> response = client.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString());
            lastDurationMs = System.currentTimeMillis() - started;
            if (response.statusCode() / 100 != 2) {
                lastError = "HTTP " + response.statusCode() + "：" + truncate(response.body(), 200);
                return text;
            }
            JsonNode root = MAPPER.readTree(response.body());
            String translated = "";
            JsonNode choices = root.path("choices");
            if (choices.isArray() && !choices.isEmpty()) {
                translated = choices.get(0).path("message").path("content").asText("");
            }
            if (translated.isBlank()) {
                translated = root.path("response").asText("");
            }
            translated = clean(translated);
            if (translated.isBlank()) {
                lastError = "翻译模型返回空文本";
                return text;
            }
            lastError = "";
            lastSuccessAt = System.currentTimeMillis();
            successCount.incrementAndGet();
            return ChineseScriptConverter.toSimplified(translated);
        } catch (Exception error) {
            lastDurationMs = System.currentTimeMillis() - started;
            lastError = error.getMessage() == null ? error.toString() : error.getMessage();
            log.debug("本地字幕翻译失败，保留原文：{}", lastError);
            return text;
        }
    }

    private static String clean(String text) {
        if (text == null) {
            return "";
        }
        String value = text.trim();
        if (value.startsWith("```")) {
            int start = value.indexOf('\n');
            int end = value.lastIndexOf("```");
            if (start >= 0 && end > start) {
                value = value.substring(start + 1, end).trim();
            }
        }
        if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("“") && value.endsWith("”")))) {
            value = value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
