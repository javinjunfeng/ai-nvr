package com.ainvr.web.service;

import com.ainvr.store.DataDir;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 独立音频事件存储，避免改变既有 AlarmEvent 的 JSON 兼容格式。 */
@Component
public final class AudioEventStore {
    public record AudioEvent(long id, String did, String type, long startAt, long endAt,
                             double score, String modelVersion, int windowCount,
                             boolean audioAvailable) {}

    private static final TypeReference<List<AudioEvent>> TYPE = new TypeReference<>() {};
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<AudioEvent> events = new ArrayList<>();
    private long nextId = 1;

    public AudioEventStore() { this(DataDir.get()); }
    public AudioEventStore(Path dataDir) {
        file = dataDir.resolve("audio").resolve("events.json");
        load();
    }

    private synchronized void load() {
        if (!Files.isRegularFile(file)) return;
        try {
            List<AudioEvent> loaded = mapper.readValue(Files.readAllBytes(file), TYPE);
            if (loaded != null) events.addAll(loaded);
            events.stream().mapToLong(AudioEvent::id).max().ifPresent(v -> nextId = v + 1);
        } catch (IOException ignored) {
            events.clear();
        }
    }

    public synchronized AudioEvent record(String did, String type, long startAt, long endAt,
                                          double score, String modelVersion, int windowCount,
                                          int cooldownSec) {
        AudioEvent existing = null;
        for (int i = events.size() - 1; i >= 0; i--) {
            AudioEvent candidate = events.get(i);
            if (candidate.did().equals(did) && candidate.type().equals(type)
                    && startAt - candidate.endAt() <= cooldownSec * 1000L) {
                existing = candidate;
                break;
            }
        }
        AudioEvent value;
        if (existing == null) {
            value = new AudioEvent(nextId++, did, type, startAt, endAt, score,
                    modelVersion, windowCount, true);
            events.add(value);
        } else {
            value = new AudioEvent(existing.id(), existing.did(), existing.type(),
                    existing.startAt(), Math.max(existing.endAt(), endAt),
                    Math.max(existing.score(), score), existing.modelVersion(),
                    existing.windowCount() + windowCount, true);
            events.set(events.indexOf(existing), value);
        }
        persist();
        return value;
    }

    public synchronized List<AudioEvent> list(String did, String type, long from, long to) {
        return events.stream().filter(e -> did == null || did.isBlank() || did.equals(e.did()))
                .filter(e -> type == null || type.isBlank() || type.equals(e.type()))
                .filter(e -> from <= 0 || e.endAt() >= from)
                .filter(e -> to <= 0 || e.startAt() <= to)
                .sorted(Comparator.comparingLong(AudioEvent::startAt).reversed()).toList();
    }

    private void persist() {
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(temp, mapper.writeValueAsBytes(events));
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) {
            // 音频识别不能阻塞视频主链路，内存事件仍可继续提供查询。
        }
    }
}
