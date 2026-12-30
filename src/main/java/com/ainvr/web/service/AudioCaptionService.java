package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.DataDir;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** 本地音频字幕存储与实时推送。最终字幕按日期写入 JSONL，临时字幕只通过 SSE 推送。 */
@Service
public class AudioCaptionService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd")
            .withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter VTT_TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
            .withZone(ZoneId.of("UTC"));
    private static final int MAX_QUERY = 5000;

    private final ObjectMapper mapper = new ObjectMapper();
    /** 旧的默认字幕目录（数据目录/audio/captions），兼容历史字幕。 */
    private final Path legacyRoot = DataDir.get().resolve("audio").resolve("captions");
    private final AppSettingsStore settings;
    private final Map<String, Set<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final Map<String, Set<Consumer<CaptionCue>>> listeners = new ConcurrentHashMap<>();

    public AudioCaptionService() {
        this(null);
    }

    @Autowired
    public AudioCaptionService(AppSettingsStore settings) {
        this.settings = settings;
    }

    /** 新字幕写入目录：配置了监控数据根目录时为 <根目录>/字幕，否则沿用数据目录。 */
    private Path writeRoot() {
        try {
            String configured = settings == null ? null : settings.monitorDataRoot();
            if (configured != null && !configured.isBlank()) {
                return Path.of(configured.trim()).toAbsolutePath().normalize().resolve("字幕");
            }
        } catch (RuntimeException ignored) {
        }
        return legacyRoot;
    }

    /** 读取顺序：新根目录优先，再读旧默认目录，兼容切换根目录前的历史字幕。 */
    private List<Path> readRoots() {
        Path current = writeRoot();
        if (current.equals(legacyRoot)) {
            return List.of(current);
        }
        return List.of(current, legacyRoot);
    }

    /** 字幕 cue，时间戳使用 epoch 毫秒；eventType 非空表示音频事件提醒（如 baby_cry/cat_meow）。 */
    public record CaptionCue(String did, long seq, long startAt, long endAt,
                             String text, String language, double confidence,
                             @JsonProperty("final") boolean fin, String eventType) {
        public CaptionCue(String did, long seq, long startAt, long endAt,
                          String text, String language, double confidence, boolean fin) {
            this(did, seq, startAt, endAt, text, language, confidence, fin, "");
        }

        public CaptionCue {
            did = did == null ? "" : did.trim();
            text = text == null ? "" : text.trim();
            language = language == null || language.isBlank() ? "auto" : language.trim();
            eventType = eventType == null ? "" : eventType.trim();
            endAt = Math.max(startAt, endAt);
            confidence = Math.max(0, Math.min(1, confidence));
        }

        public Map<String, Object> asMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("did", did);
            out.put("seq", seq);
            out.put("startAt", startAt);
            out.put("endAt", endAt);
            out.put("text", text);
            out.put("language", language);
            out.put("confidence", confidence);
            out.put("final", fin);
            if (!eventType.isBlank()) {
                out.put("eventType", eventType);
            }
            return out;
        }
    }

    /** 发布实时字幕或音频事件提醒。文字字幕最终结果落盘，临时结果/事件提醒仅推送。 */
    public void publish(CaptionCue cue) {
        if (cue == null || cue.did().isBlank() || (cue.text().isBlank() && cue.eventType().isBlank())) {
            return;
        }
        if (!cue.text().isBlank()) {
            String simplified = ChineseScriptConverter.toSimplified(cue.text());
            if (!simplified.equals(cue.text())) {
                cue = new CaptionCue(cue.did(), cue.seq(), cue.startAt(), cue.endAt(),
                        simplified, cue.language(), cue.confidence(), cue.fin(), cue.eventType());
            }
        }
        if (cue.fin() && !cue.text().isBlank()) {
            persist(cue);
        }
        Set<SseEmitter> group = emitters.get(cue.did());
        if (group != null) {
            for (SseEmitter emitter : List.copyOf(group)) {
                try {
                    emitter.send(SseEmitter.event().name("caption")
                            .data(cue.asMap(), MediaType.APPLICATION_JSON));
                } catch (Exception e) {
                    remove(cue.did(), emitter);
                }
            }
        }
        Set<Consumer<CaptionCue>> callbacks = listeners.get(cue.did());
        if (callbacks != null) {
            for (Consumer<CaptionCue> callback : List.copyOf(callbacks)) {
                try {
                    callback.accept(cue);
                } catch (RuntimeException error) {
                    callbacks.remove(callback);
                }
            }
        }
    }

    public void addListener(String did, Consumer<CaptionCue> listener) {
        if (did != null && !did.isBlank() && listener != null) {
            listeners.computeIfAbsent(did.trim(), ignored -> ConcurrentHashMap.newKeySet()).add(listener);
        }
    }

    public void removeListener(String did, Consumer<CaptionCue> listener) {
        Set<Consumer<CaptionCue>> group = listeners.get(did);
        if (group != null) {
            group.remove(listener);
            if (group.isEmpty()) {
                listeners.remove(did, group);
            }
        }
    }

    public SseEmitter subscribe(String did) {
        if (did == null || did.isBlank()) {
            return null;
        }
        String key = did.trim();
        SseEmitter emitter = new SseEmitter(0L);
        emitters.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet()).add(emitter);
        emitter.onCompletion(() -> remove(key, emitter));
        emitter.onTimeout(() -> remove(key, emitter));
        emitter.onError(error -> remove(key, emitter));
        try {
            emitter.send(SseEmitter.event().comment("connected"));
        } catch (IOException e) {
            remove(key, emitter);
        }
        return emitter;
    }

    public List<CaptionCue> query(String did, Long fromMs, Long toMs, int limit) {
        if (did == null || did.isBlank()) {
            return List.of();
        }
        long from = fromMs == null ? Long.MIN_VALUE : fromMs;
        long to = toMs == null ? Long.MAX_VALUE : toMs;
        if (to < from) {
            long swap = from;
            from = to;
            to = swap;
        }
        final long queryFrom = from;
        final long queryTo = to;
        int max = Math.max(1, Math.min(MAX_QUERY, limit));
        List<CaptionCue> out = new ArrayList<>();
        try {
            for (Path root : readRoots()) {
                if (!Files.isDirectory(root)) {
                    continue;
                }
                try (var files = Files.list(root)) {
                    files.filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                            .sorted()
                            .forEach(path -> readFile(path, did.trim(), queryFrom, queryTo, max, out));
                }
            }
        } catch (IOException ignore) {
            return out;
        }
        out.sort(Comparator.comparingLong(CaptionCue::startAt).thenComparingLong(CaptionCue::seq));
        return out.size() > max ? new ArrayList<>(out.subList(0, max)) : out;
    }

    public String webVtt(String did, Long fromMs, Long toMs, int limit) {
        StringBuilder out = new StringBuilder("WEBVTT\n\n");
        List<CaptionCue> cues = query(did, fromMs, toMs, limit);
        long base = fromMs != null ? Math.max(0, fromMs) : (cues.isEmpty() ? 0 : cues.get(0).startAt());
        int index = 1;
        for (CaptionCue cue : cues) {
            out.append(index++).append('\n')
                    .append(formatVtt(cue.startAt() - base)).append(" --> ")
                    .append(formatVtt(cue.endAt() - base)).append('\n')
                    .append(cue.text()).append("\n\n");
        }
        return out.toString();
    }

    public String srt(String did, Long fromMs, Long toMs, int limit) {
        StringBuilder out = new StringBuilder();
        List<CaptionCue> cues = query(did, fromMs, toMs, limit);
        long base = fromMs != null ? Math.max(0, fromMs) : (cues.isEmpty() ? 0 : cues.get(0).startAt());
        int index = 1;
        for (CaptionCue cue : cues) {
            out.append(index++).append('\n')
                    .append(formatSrt(cue.startAt() - base)).append(" --> ")
                    .append(formatSrt(cue.endAt() - base)).append('\n')
                    .append(cue.text()).append("\n\n");
        }
        return out.toString();
    }

    private void persist(CaptionCue cue) {
        try {
            Path root = writeRoot();
            Files.createDirectories(root);
            Path file = root.resolve(DAY.format(Instant.ofEpochMilli(cue.startAt())) + ".jsonl");
            String line = mapper.writeValueAsString(cue.asMap()) + "\n";
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        } catch (IOException ignore) {
            // 字幕落盘失败不应影响实时识别或预览。
        }
    }

    private void readFile(Path path, String did, long from, long to, int max, List<CaptionCue> out) {
        if (out.size() >= max) {
            return;
        }
        try (var lines = Files.lines(path, StandardCharsets.UTF_8)) {
            lines.forEach(line -> {
                if (out.size() >= max || line.isBlank()) {
                    return;
                }
                try {
                    CaptionCue cue = mapper.readValue(line, CaptionCue.class);
                    if (did.equals(cue.did()) && cue.endAt() >= from && cue.startAt() <= to) {
                        if (!cue.text().isBlank()) {
                            String simplified = ChineseScriptConverter.toSimplified(cue.text());
                            if (!simplified.equals(cue.text())) {
                                cue = new CaptionCue(cue.did(), cue.seq(), cue.startAt(), cue.endAt(),
                                        simplified, cue.language(), cue.confidence(), cue.fin(), cue.eventType());
                            }
                        }
                        out.add(cue);
                    }
                } catch (Exception ignore) {
                    // 忽略损坏行，保留同一文件中的其它字幕。
                }
            });
        } catch (IOException ignore) {
            // 文件可能正在轮转或被清理，跳过当前文件即可。
        }
    }

    private void remove(String did, SseEmitter emitter) {
        Set<SseEmitter> group = emitters.get(did);
        if (group != null) {
            group.remove(emitter);
            if (group.isEmpty()) {
                emitters.remove(did, group);
            }
        }
    }

    private static String formatVtt(long durationMs) {
        long ms = Math.max(0, durationMs);
        long hours = ms / 3_600_000L;
        long minutes = (ms / 60_000L) % 60;
        long seconds = (ms / 1_000L) % 60;
        long millis = ms % 1_000L;
        return String.format("%02d:%02d:%02d.%03d", hours, minutes, seconds, millis);
    }

    private static String formatSrt(long epochMs) {
        return formatVtt(epochMs).replace('.', ',');
    }

    @PreDestroy
    void shutdown() {
        for (Set<SseEmitter> group : emitters.values()) {
            for (SseEmitter emitter : group) {
                emitter.complete();
            }
        }
        emitters.clear();
        listeners.clear();
    }
}
