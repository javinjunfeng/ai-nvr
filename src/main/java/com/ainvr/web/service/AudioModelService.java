package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.DataDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** 音频分类与本地 ASR 模型的下载、状态和路径管理。 */
@Service
public class AudioModelService {
    private static final Logger log = LoggerFactory.getLogger(AudioModelService.class);

    public static final String CLASSIFIER = "classifier";
    public static final String ASR = "asr";
    public static final String DEFAULT_CLASSIFIER_URL =
            "https://huggingface.co/onnx-community/ast-finetuned-audioset-10-10-0.4593-ONNX/resolve/main/onnx/model.onnx";
    public static final String DEFAULT_ASR_URL =
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small.bin";

    private static final String CLASSIFIER_FILE = "audio_events.onnx";
    private static final String ASR_FILE = "ggml-small.bin";
    private static final long MIN_BYTES = 64 * 1024L;

    private final AppSettingsStore settings;
    private final Map<String, DownloadState> downloads = new java.util.concurrent.ConcurrentHashMap<>();

    public AudioModelService(AppSettingsStore settings) {
        this.settings = settings;
    }

    public Path classifierModelPath() {
        return DataDir.get().resolve("models").resolve(CLASSIFIER_FILE).toAbsolutePath().normalize();
    }

    public Path asrModelPath() {
        String configured = settings.audioSettings().modelPath();
        if (configured != null && !configured.isBlank()) {
            try {
                return Path.of(configured).toAbsolutePath().normalize();
            } catch (RuntimeException ignored) {
                // 非法路径回退到默认目录，状态接口仍能正常返回。
            }
        }
        return DataDir.get().resolve("models").resolve(ASR_FILE).toAbsolutePath().normalize();
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(CLASSIFIER, modelStatus(CLASSIFIER));
        out.put(ASR, modelStatus(ASR));
        out.put("recommendations", recommendations());
        return out;
    }

    public Map<String, Object> modelStatus(String kind) {
        String normalized = normalizeKind(kind);
        DownloadState dl = downloads.get(normalized);
        Path path = path(normalized);
        boolean ready = Files.isRegularFile(path) && readable(path);
        String state = dl != null && dl.running ? "downloading" : ready ? "ready" : "missing";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", normalized);
        out.put("state", state);
        out.put("ready", ready);
        out.put("path", path.toString());
        out.put("fileName", path.getFileName().toString());
        out.put("modelUrl", effectiveUrl(normalized));
        out.put("defaultModelUrl", defaultUrl(normalized));
        if (dl != null) {
            out.put("downloadReceived", dl.received);
            out.put("downloadTotal", dl.total);
            out.put("downloadProgress", dl.total > 0
                    ? Math.min(100, Math.round(dl.received * 100.0 / dl.total)) : -1);
            if (dl.error != null) out.put("downloadError", dl.error);
        }
        if (ASR.equals(normalized)) {
            out.put("language", settings.audioSettings().language());
            out.put("cpuThreads", settings.audioSettings().cpuThreads());
            out.put("recommendedModel", "ggml-small.bin");
        } else {
            out.put("recommendedWindowSec", 5.0);
            out.put("recommendedHopSec", 0.75);
            out.put("recommendedThreshold", settings.audioSettings().threshold());
            out.put("recommendedConfirmWindows", "3 个窗口至少 2 个");
        }
        return out;
    }

    public Map<String, Object> recommendations() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("classifier", Map.of("file", CLASSIFIER_FILE, "windowSec", 5.0,
                "hopSec", 0.75, "threshold", 0.75, "confirmWindows", 3,
                "confirmRequired", 2, "cooldownSec", 45));
        out.put("asr", Map.of("file", ASR_FILE, "model", "whisper.cpp small",
                "language", "auto", "cpuThreads", 2, "vadSilenceMs", 500,
                "segmentMinSec", 5, "segmentMaxSec", 15));
        return out;
    }

    public synchronized boolean startDownload(String kind, String urlOverride) {
        String normalized = normalizeKind(kind);
        DownloadState current = downloads.get(normalized);
        if (current != null && current.running) return false;
        boolean customUrl = urlOverride != null && !urlOverride.isBlank();
        String url = customUrl ? urlOverride.trim() : defaultUrl(normalized);
        validateUrl(url);
        if (customUrl) {
            if (CLASSIFIER.equals(normalized)) settings.saveAudioClassifierModelUrl(url);
            else settings.saveAudioAsrModelUrl(url);
        } else {
            if (CLASSIFIER.equals(normalized)) settings.saveAudioClassifierModelUrl(null);
            else settings.saveAudioAsrModelUrl(null);
        }
        DownloadState state = new DownloadState();
        state.running = true;
        downloads.put(normalized, state);
        Thread thread = new Thread(() -> download(normalized, url, state),
                "audio-" + normalized + "-model-download");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    private void download(String kind, String url, DownloadState state) {
        Path dst = path(kind);
        Path tmp = dst.resolveSibling(dst.getFileName() + ".part");
        try {
            Files.createDirectories(dst.getParent());
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(20)).build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMinutes(30)).header("User-Agent", "aiNVR/2.5")
                    .GET().build();
            HttpResponse<InputStream> response = client.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 != 2) throw new IOException("HTTP " + response.statusCode());
            state.total = response.headers().firstValueAsLong("Content-Length").orElse(-1);
            long received = 0;
            try (InputStream input = response.body();
                 java.io.OutputStream output = Files.newOutputStream(tmp)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) > 0) {
                    output.write(buffer, 0, read);
                    received += read;
                    state.received = received;
                }
            }
            if (received < MIN_BYTES) throw new IOException("下载内容过小，不是有效模型文件");
            try {
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("音频{}模型下载完成：{}（{} KB）", kind, dst, received / 1024);
        } catch (Exception error) {
            state.error = error.getMessage() == null ? error.toString() : error.getMessage();
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            log.warn("音频{}模型下载失败：{}", kind, state.error);
        } finally {
            state.running = false;
        }
    }

    private String effectiveUrl(String kind) {
        String configured = CLASSIFIER.equals(kind)
                ? settings.audioClassifierModelUrl() : settings.audioAsrModelUrl();
        return configured == null || configured.isBlank() ? defaultUrl(kind) : configured.trim();
    }

    private String defaultUrl(String kind) {
        return CLASSIFIER.equals(kind) ? DEFAULT_CLASSIFIER_URL : DEFAULT_ASR_URL;
    }

    private Path path(String kind) {
        return CLASSIFIER.equals(normalizeKind(kind)) ? classifierModelPath() : asrModelPath();
    }

    private static String normalizeKind(String kind) {
        if (ASR.equalsIgnoreCase(kind)) return ASR;
        if (CLASSIFIER.equalsIgnoreCase(kind)) return CLASSIFIER;
        throw new IllegalArgumentException("模型类型必须是 classifier 或 asr");
    }

    private static boolean readable(Path path) {
        try { return Files.isReadable(path) && Files.size(path) >= MIN_BYTES; }
        catch (IOException ignored) { return false; }
    }

    private static void validateUrl(String url) {
        if (url == null || url.length() > 2000) {
            throw new IllegalArgumentException("下载地址不能为空且不能超过 2000 个字符");
        }
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if (uri.getHost() == null || !("http".equalsIgnoreCase(scheme)
                    || "https".equalsIgnoreCase(scheme))) {
                throw new IllegalArgumentException("下载地址需为有效的 http/https 地址");
            }
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("下载地址需为有效的 http/https 地址", error);
        }
    }

    private static final class DownloadState {
        volatile boolean running;
        volatile long received;
        volatile long total;
        volatile String error;
    }
}
