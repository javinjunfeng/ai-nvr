package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.AudioSettings;
import com.ainvr.store.DataDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * whisper.cpp 本地语音识别适配器。
 *
 * <p>将 16kHz 单声道 PCM 写成 WAV 临时文件，调用本机 {@code whisper-cli} 生成文本并解析为字幕。
 * 可执行文件查找顺序：系统属性 {@code ainvr.whisper.cpp} → 环境变量 {@code AINVR_WHISPER_CLI}
 * → 数据目录 {@code bin/whisper-cli} → PATH 中的 {@code whisper-cli}。模型缺失、执行器缺失或
 * 识别失败时返回空结果，不伪造字幕。</p>
 */
@Service
public class LocalWhisperSpeechToTextService implements SpeechToTextService {
    private static final Logger log = LoggerFactory.getLogger(LocalWhisperSpeechToTextService.class);

    private static final String DEFAULT_EXECUTABLE = "whisper-cli";
    private static final String DEFAULT_MODEL_FILE = "ggml-base.bin";
    private static final String WINDOWS_EXE = ".exe";

    private final AppSettingsStore settings;
    private final SubtitleTranslationService translation;
    private final AtomicLong invokeCount = new AtomicLong();
    private final AtomicLong successCount = new AtomicLong();
    private volatile long lastInvokeAt;
    private volatile long lastSuccessAt;
    private volatile long lastDurationMs;
    private volatile String lastError = "";
    private volatile String lastText = "";

    public LocalWhisperSpeechToTextService(AppSettingsStore settings) {
        this(settings, null);
    }

    @Autowired
    public LocalWhisperSpeechToTextService(AppSettingsStore settings,
                                           SubtitleTranslationService translation) {
        this.settings = settings;
        this.translation = translation;
    }

    @Override
    public Map<String, Object> status() {
        AudioSettings cfg = settings.audioSettings();
        Path model = resolveModel(cfg);
        String configuredExecutor = configuredExecutable();
        Path executor = resolveExecutable(configuredExecutor);
        boolean modelAvailable = model != null && Files.isRegularFile(model) && Files.isReadable(model);
        boolean executorAvailable = executor != null;
        boolean ready = cfg.asrEnabled() && modelAvailable && executorAvailable;
        String reason;
        if (!cfg.asrEnabled()) {
            reason = "disabled";
        } else if (!modelAvailable) {
            reason = "model_missing";
        } else if (!executorAvailable) {
            reason = "executor_missing";
        } else {
            reason = "ready";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", cfg.asrEnabled());
        out.put("ready", ready);
        out.put("modelAvailable", modelAvailable);
        out.put("model", model == null ? "" : model.toString());
        out.put("executor", configuredExecutor);
        out.put("executorAvailable", executorAvailable);
        out.put("executorPath", executor == null ? "" : executor.toString());
        out.put("reason", reason);
        out.put("language", cfg.language());
        out.put("cpuThreads", cfg.cpuThreads());
        out.put("invokeCount", invokeCount.get());
        out.put("successCount", successCount.get());
        out.put("lastInvokeAt", lastInvokeAt);
        out.put("lastSuccessAt", lastSuccessAt);
        out.put("lastDurationMs", lastDurationMs);
        out.put("lastError", lastError);
        out.put("lastText", lastText.length() > 200 ? lastText.substring(0, 200) : lastText);
        return out;
    }

    @Override
    public Optional<Transcription> transcribe(short[] pcm16k, String language) {
        AudioSettings cfg = settings.audioSettings();
        if (!cfg.asrEnabled() || pcm16k == null || pcm16k.length == 0) {
            return Optional.empty();
        }
        Path model = resolveModel(cfg);
        Path executor = resolveExecutable(configuredExecutable());
        if (model == null || !Files.isRegularFile(model) || !Files.isReadable(model) || executor == null) {
            return Optional.empty();
        }
        Path tempDir = null;
        long started = System.currentTimeMillis();
        invokeCount.incrementAndGet();
        lastInvokeAt = started;
        try {
            tempDir = Files.createTempDirectory("ainvr-whisper-");
            Path wav = tempDir.resolve("audio.wav");
            writeWav(wav, pcm16k);
            Path prefix = tempDir.resolve("result");
            Path logFile = tempDir.resolve("whisper.log");
            String lang = effectiveLanguage(language);
            List<String> command = new ArrayList<>();
            command.add(executor.toString());
            command.add("-m");
            command.add(model.toString());
            command.add("-f");
            command.add(wav.toString());
            command.add("-l");
            command.add(lang);
            command.add("-t");
            command.add(String.valueOf(cfg.cpuThreads()));
            command.add("-nt");
            command.add("-mc");
            command.add("0");
            command.add("-sns");
            command.add("-nth");
            command.add("0.75");
            command.add("-nf");
            if (language != null && (language.contains("zh") || language.contains("yue"))) {
                command.add("--prompt");
                command.add("请用普通话简体中文转写；如为方言，请尽量转换为普通话表达。");
            }
            command.add("-otxt");
            command.add("-of");
            command.add(prefix.toString());
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(tempDir.toFile());
            builder.redirectErrorStream(true);
            builder.redirectOutput(logFile.toFile());
            Process process = builder.start();
            long timeoutSeconds = Long.getLong("ainvr.whisper.timeoutSec", 180L);
            boolean finished = process.waitFor(Math.max(5L, timeoutSeconds), TimeUnit.SECONDS);
            lastDurationMs = System.currentTimeMillis() - started;
            if (!finished) {
                process.destroyForcibly();
                lastError = "whisper.cpp 识别超时（" + timeoutSeconds + "s）";
                log.warn("whisper.cpp 识别超时（{}s），已终止", timeoutSeconds);
                return Optional.empty();
            }
            if (process.exitValue() != 0) {
                lastError = "whisper.cpp exit=" + process.exitValue() + "：" + tail(logFile);
                log.warn("whisper.cpp 识别失败 exit={}：{}", process.exitValue(), tail(logFile));
                return Optional.empty();
            }
            Path textFile = tempDir.resolve("result.txt");
            if (!Files.isRegularFile(textFile)) {
                lastError = "whisper.cpp 未生成结果文件：" + tail(logFile);
                log.warn("whisper.cpp 未生成结果文件：{}", tail(logFile));
                return Optional.empty();
            }
            String text = ChineseScriptConverter.toSimplified(
                    Files.readString(textFile, StandardCharsets.UTF_8).trim());
            if (text.isEmpty()) {
                lastError = "whisper.cpp 返回空文本";
                return Optional.empty();
            }
            if (isLikelyHallucination(text)) {
                lastError = "已过滤疑似幻听文本：" + (text.length() > 80 ? text.substring(0, 80) : text);
                log.debug("忽略 whisper 疑似幻听文本：{}", text);
                return Optional.empty();
            }
            if (translation != null) {
                text = translation.translate(text);
            }
            lastError = "";
            lastText = text;
            successCount.incrementAndGet();
            lastSuccessAt = System.currentTimeMillis();
            return Optional.of(new Transcription(text, lang, 0.0));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception error) {
            lastDurationMs = System.currentTimeMillis() - started;
            lastError = "whisper.cpp 调用异常：" + error;
            log.warn("whisper.cpp 调用异常：{}", error.toString());
            return Optional.empty();
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static String configuredExecutable() {
        String property = System.getProperty("ainvr.whisper.cpp");
        if (property != null && !property.isBlank()) {
            return property.trim();
        }
        String env = System.getenv("AINVR_WHISPER_CLI");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        return DEFAULT_EXECUTABLE;
    }

    private static Path resolveModel(AudioSettings cfg) {
        try {
            if (cfg.modelPath() != null && !cfg.modelPath().isBlank()) {
                return Path.of(cfg.modelPath()).toAbsolutePath().normalize();
            }
            return DataDir.get().resolve("models").resolve(DEFAULT_MODEL_FILE).toAbsolutePath().normalize();
        } catch (RuntimeException invalidPath) {
            return null;
        }
    }

    private static Path resolveExecutable(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        String value = configured.trim();
        boolean hasSeparator = value.contains("/") || value.contains("\\");
        if (hasSeparator) {
            Path p = Path.of(value).toAbsolutePath().normalize();
            if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                return p;
            }
            if (isWindows()) {
                Path exe = Path.of(p.toString() + WINDOWS_EXE);
                if (Files.isRegularFile(exe) && Files.isExecutable(exe)) {
                    return exe;
                }
            }
            return null;
        }
        // 优先数据目录下的 bin，便于把 whisper-cli 随数据目录部署而不改 PATH
        try {
            Path local = DataDir.get().resolve("bin").resolve(value).toAbsolutePath().normalize();
            if (Files.isRegularFile(local) && Files.isExecutable(local)) {
                return local;
            }
            if (isWindows()) {
                Path localExe = Path.of(local.toString() + WINDOWS_EXE);
                if (Files.isRegularFile(localExe) && Files.isExecutable(localExe)) {
                    return localExe;
                }
            }
        } catch (RuntimeException ignored) {
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        for (String dir : pathEnv.split(File.pathSeparator)) {
            if (dir == null || dir.isBlank()) {
                continue;
            }
            try {
                Path candidate = Path.of(dir).resolve(value);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate.toAbsolutePath().normalize();
                }
                if (isWindows()) {
                    Path exe = Path.of(candidate.toString() + WINDOWS_EXE);
                    if (Files.isRegularFile(exe) && Files.isExecutable(exe)) {
                        return exe.toAbsolutePath().normalize();
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        return null;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 过滤静音/噪声下 Whisper 常见的幻听字幕与重复单字。 */
    static boolean isLikelyHallucination(String text) {
        if (text == null) {
            return true;
        }
        String compact = text.replaceAll("\\s+", "").trim();
        if (compact.isEmpty()) {
            return true;
        }
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("字幕by") || lower.contains("字幕由") || lower.contains("索兰娅")
                || lower.contains("amara.org") || lower.contains("请不吝点赞")
                || (lower.contains("订阅") && lower.contains("转发"))
                || (lower.contains("subscribe"))
                || (lower.matches(".*(thanks|thank you|thx).*watching.*"))) {
            return true;
        }
        if (compact.matches("^[（(].*[)）]$") && compact.matches(".*(字幕|subtitle|amara).*")) {
            return true;
        }
        if (compact.matches("^(.)\\1{3,}$")) {
            return true;
        }
        return compact.matches("^[\\p{Punct}，。！？、；：…—\\-]+$");
    }

    private static String effectiveLanguage(String language) {
        if (language == null || language.isBlank()) {
            return "auto";
        }
        String value = language.trim();
        if (value.contains(",") || "auto".equalsIgnoreCase(value)) {
            return "auto";
        }
        return value;
    }

    private static void writeWav(Path file, short[] pcm) throws IOException {
        int dataBytes = pcm.length * 2;
        try (OutputStream out = Files.newOutputStream(file)) {
            out.write(new byte[]{'R', 'I', 'F', 'F'});
            writeIntLE(out, 36 + dataBytes);
            out.write(new byte[]{'W', 'A', 'V', 'E'});
            out.write(new byte[]{'f', 'm', 't', ' '});
            writeIntLE(out, 16);
            writeShortLE(out, 1); // PCM
            writeShortLE(out, 1); // mono
            writeIntLE(out, 16_000);
            writeIntLE(out, 16_000 * 2);
            writeShortLE(out, 2);
            writeShortLE(out, 16);
            out.write(new byte[]{'d', 'a', 't', 'a'});
            writeIntLE(out, dataBytes);
            byte[] buffer = new byte[8192];
            int pos = 0;
            for (short sample : pcm) {
                buffer[pos++] = (byte) (sample & 0xff);
                buffer[pos++] = (byte) ((sample >> 8) & 0xff);
                if (pos == buffer.length) {
                    out.write(buffer);
                    pos = 0;
                }
            }
            if (pos > 0) {
                out.write(buffer, 0, pos);
            }
        }
    }

    private static void writeIntLE(OutputStream out, int value) throws IOException {
        out.write(value & 0xff);
        out.write((value >> 8) & 0xff);
        out.write((value >> 16) & 0xff);
        out.write((value >> 24) & 0xff);
    }

    private static void writeShortLE(OutputStream out, int value) throws IOException {
        out.write(value & 0xff);
        out.write((value >> 8) & 0xff);
    }

    private static String tail(Path logFile) {
        try {
            if (logFile == null || !Files.isRegularFile(logFile)) {
                return "";
            }
            String text = Files.readString(logFile, StandardCharsets.UTF_8).trim();
            return text.length() > 600 ? text.substring(text.length() - 600) : text;
        } catch (IOException ignored) {
            return "";
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
