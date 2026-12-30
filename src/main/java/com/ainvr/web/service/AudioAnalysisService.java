package com.ainvr.web.service;

import com.ainvr.hub.CameraConnector;
import com.ainvr.hub.StreamHub;
import com.ainvr.hub.StreamSink;
import com.ainvr.miss.MissPacket;
import com.ainvr.model.CameraDevice;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.AudioSettings;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 独立音频分析服务。默认关闭，启用后复用 StreamHub 订阅，不影响视频消费者。 */
@Service
public class AudioAnalysisService {
    private static final Logger log = LoggerFactory.getLogger(AudioAnalysisService.class);

    public record Classification(String type, double score) {}
    public interface Classifier {
        List<Classification> classify(short[] pcm16k);

        default Map<String, Object> status() {
            return Map.of();
        }
    }

    /** AST 模型按 10 秒片段训练；5 秒有效音频 + 补零可稳定达到默认阈值，步进 0.75 秒。 */
    private static final int WINDOW = 80_000;
    private static final int HOP = 12_000;
    private static final int MAX_BUFFER = 480_000;
    private static final double VAD_THRESHOLD = 0.008;
    private static final int MIN_SPEECH_SAMPLES = 8_000;
    private static final int MIN_VOICED_SAMPLES = 4_800;
    private static final long SPEECH_END_SILENCE_MS = 1_500;
    private final StreamHub hub;
    private final CameraConnector connector;
    private final DeviceCatalog catalog;
    private final AppSettingsStore settings;
    private final AudioEventStore eventStore;
    private final Classifier classifier;
    private final SpeechToTextService speech;
    private final AudioCaptionService captions;
    private final Map<String, StreamSink> sinks = new ConcurrentHashMap<>();
    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> classifyBusy = new ConcurrentHashMap<>();
    private final AtomicLong audioPackets = new AtomicLong();
    private final AtomicLong emptyDecode = new AtomicLong();
    private final AtomicLong decodedSamples = new AtomicLong();
    private final AtomicLong voicedPackets = new AtomicLong();
    private final AtomicLong windowsAnalyzed = new AtomicLong();
    private final AtomicLong speechSubmitted = new AtomicLong();
    private final AtomicLong speechDiscardedShort = new AtomicLong();
    private final AtomicLong maxSpeechBuffer = new AtomicLong();
    private final AtomicLong speechNoResult = new AtomicLong();
    private final AtomicLong captionsPublished = new AtomicLong();
    private volatile int lastAudioCodec = -1;
    private volatile long lastAudioAt;
    private volatile long lastVoicedAt;
    private volatile double maxRms;
    private volatile String lastAudioError = "";
    private final ExecutorService classifyWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "audio-classify");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService speechWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "audio-speech");
        t.setDaemon(true);
        return t;
    });
    /** 设备目录异步刷新（启动 3s 后才拉取），定期重试订阅，避免重启后一直无订阅。 */
    private final ScheduledExecutorService syncScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "audio-subscription-sync");
        t.setDaemon(true);
        return t;
    });

    public AudioAnalysisService(StreamHub hub, CameraConnector connector, DeviceCatalog catalog,
                                AppSettingsStore settings, AudioEventStore eventStore) {
        this(hub, connector, catalog, settings, eventStore, pcm -> List.of(), null, null);
    }

    /** 兼容旧装配入口：不接分类器。 */
    public AudioAnalysisService(StreamHub hub, CameraConnector connector, DeviceCatalog catalog,
                                AppSettingsStore settings, AudioEventStore eventStore,
                                SpeechToTextService speech, AudioCaptionService captions) {
        this(hub, connector, catalog, settings, eventStore, pcm -> List.of(), speech, captions);
    }

    @Autowired
    public AudioAnalysisService(StreamHub hub, CameraConnector connector, DeviceCatalog catalog,
                                AppSettingsStore settings, AudioEventStore eventStore,
                                SpeechToTextService speech, AudioCaptionService captions,
                                Classifier classifier) {
        this(hub, connector, catalog, settings, eventStore, classifier, speech, captions);
    }

    AudioAnalysisService(StreamHub hub, CameraConnector connector, DeviceCatalog catalog,
                         AppSettingsStore settings, AudioEventStore eventStore,
                         Classifier classifier) {
        this(hub, connector, catalog, settings, eventStore, classifier, null, null);
    }

    private AudioAnalysisService(StreamHub hub, CameraConnector connector, DeviceCatalog catalog,
                                 AppSettingsStore settings, AudioEventStore eventStore,
                                 Classifier classifier, SpeechToTextService speech,
                                 AudioCaptionService captions) {
        this.hub = hub;
        this.connector = connector;
        this.catalog = catalog;
        this.settings = settings;
        this.eventStore = eventStore;
        this.classifier = classifier == null ? pcm -> List.of() : classifier;
        this.speech = speech;
        this.captions = captions;
    }

    @PostConstruct
    void initialize() {
        if (settings.audioSettings().enabled()) {
            syncSubscriptions();
        }
        syncScheduler.scheduleWithFixedDelay(this::safeSyncSubscriptions, 5, 5, TimeUnit.SECONDS);
    }

    private void safeSyncSubscriptions() {
        try {
            if (settings.audioSettings().enabled()) {
                syncSubscriptions();
            }
        } catch (Throwable error) {
            log.debug("音频分析订阅同步失败：{}", error.toString());
        }
    }

    @PreDestroy
    public void shutdown() {
        for (String did : new ArrayList<>(sinks.keySet())) stop(did);
        for (State state : states.values()) state.closeDecoder();
        syncScheduler.shutdownNow();
        classifyWorker.shutdownNow();
        speechWorker.shutdownNow();
    }

    /** 根据当前设置订阅在线摄像头。设置页保存后可再次调用此方法刷新。 */
    public synchronized void syncSubscriptions() {
        AudioSettings cfg = settings.audioSettings();
        if (!cfg.enabled()) {
            for (String did : new ArrayList<>(sinks.keySet())) stop(did);
            return;
        }
        for (CameraDevice device : catalog.all()) {
            if (device != null && device.online()) start(device);
        }
        for (String did : new ArrayList<>(sinks.keySet())) {
            if (catalog.find(did).isEmpty()) stop(did);
        }
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", settings.audioSettings().enabled());
        out.put("subscriptions", sinks.size());
        out.put("classifier", classifier.getClass().getSimpleName());
        out.put("classifierStatus", classifier.status());
        Map<String, Object> diag = new LinkedHashMap<>();
        diag.put("audioPackets", audioPackets.get());
        diag.put("emptyDecode", emptyDecode.get());
        diag.put("decodedSamples", decodedSamples.get());
        diag.put("voicedPackets", voicedPackets.get());
        diag.put("windowsAnalyzed", windowsAnalyzed.get());
        diag.put("speechSubmitted", speechSubmitted.get());
        diag.put("speechDiscardedShort", speechDiscardedShort.get());
        diag.put("maxSpeechBuffer", maxSpeechBuffer.get());
        diag.put("speechNoResult", speechNoResult.get());
        diag.put("captionsPublished", captionsPublished.get());
        diag.put("lastAudioCodec", lastAudioCodec);
        diag.put("lastAudioAt", lastAudioAt);
        diag.put("lastVoicedAt", lastVoicedAt);
        diag.put("maxRms", Math.round(maxRms * 10000) / 10000.0);
        diag.put("lastError", lastAudioError);
        out.put("diagnostics", diag);
        return out;
    }

    public List<AudioEventStore.AudioEvent> events(String did, String type, long from, long to) {
        return eventStore.list(did, type, from, to);
    }

    private void start(CameraDevice device) {
        if (sinks.containsKey(device.did())) return;
        State state = states.computeIfAbsent(device.did(), ignored -> new State());
        StreamSink sink = new StreamSink() {
            @Override public void onReset(int generation) { state.reset(); }
            @Override public void onPacket(MissPacket packet, int generation) {
                process(device.did(), state, packet);
            }
        };
        try {
            hub.subscribe(device.did(), device.model(), connector.openerFor(device), sink);
            sinks.put(device.did(), sink);
        } catch (RuntimeException e) {
            state.reset();
            log.debug("[{}] 音频分析订阅失败：{}", device.did(), e.toString());
        }
    }

    private void stop(String did) {
        StreamSink sink = sinks.remove(did);
        if (sink != null) hub.unsubscribe(did, sink);
        State state = states.get(did);
        if (state != null) {
            state.reset();
            state.closeDecoder();
        }
    }

    private void process(String did, State state, MissPacket packet) {
        if (packet == null || packet.isVideo()) return;
        audioPackets.incrementAndGet();
        lastAudioCodec = packet.codecId();
        lastAudioAt = System.currentTimeMillis();
        short[] samples = AudioDecoder.decode(packet, state.opusDecoder());
        if (samples.length == 0) {
            emptyDecode.incrementAndGet();
            lastAudioError = "音频解码为空 codec=" + packet.codecId();
            return;
        }
        decodedSamples.addAndGet(samples.length);
        synchronized (state) {
            if (state.lastTimestamp >= 0 && packet.timestampMs() + 100 < state.lastTimestamp) state.reset();
            state.lastTimestamp = packet.timestampMs();
            long ts = state.wallTime(packet.timestampMs());
            for (short sample : samples) state.buffer.addLast(sample);
            while (state.buffer.size() > MAX_BUFFER) state.buffer.removeFirst();
            processSpeech(did, state, samples, ts);
            while (state.buffer.size() >= WINDOW) {
                short[] window = new short[WINDOW];
                int i = 0;
                for (short sample : state.buffer) {
                    if (i == WINDOW) break;
                    window[i++] = sample;
                }
                long end = Math.max(0, ts);
                long start = Math.max(0, end - 5000);
                analyzeWindow(did, state, window, start, end);
                for (int n = 0; n < HOP && !state.buffer.isEmpty(); n++) state.buffer.removeFirst();
            }
        }
    }

    private void processSpeech(String did, State state, short[] samples, long timestampMs) {
        AudioSettings cfg = settings.audioSettings();
        if (!cfg.asrEnabled() || speech == null || captions == null) return;
        double rms = rms(samples);
        if (rms > maxRms) maxRms = rms;
        boolean voice = rms >= VAD_THRESHOLD;
        if (voice) {
            voicedPackets.incrementAndGet();
            lastVoicedAt = System.currentTimeMillis();
            if (state.speechStartAt < 0) {
                state.speechStartAt = Math.max(0, timestampMs - samples.length * 1000L / 16_000L);
            }
            for (short sample : samples) state.speechBuffer.addLast(sample);
            while (state.speechBuffer.size() > 240_000) state.speechBuffer.removeFirst();
            if (state.speechBuffer.size() > maxSpeechBuffer.get()) maxSpeechBuffer.set(state.speechBuffer.size());
            state.speechVoicedSamples += samples.length;
            state.lastVoiceAt = timestampMs;
        } else if (state.speechStartAt >= 0) {
            // 语音结束后的 500ms 静音也保留，便于 whisper 正确断句；至少累计 1.5 秒才转写。
            for (short sample : samples) state.speechBuffer.addLast(sample);
            while (state.speechBuffer.size() > 240_000) state.speechBuffer.removeFirst();
            if (state.speechBuffer.size() > maxSpeechBuffer.get()) maxSpeechBuffer.set(state.speechBuffer.size());
            if (timestampMs - state.lastVoiceAt < SPEECH_END_SILENCE_MS) return;
            if (state.speechBuffer.size() < MIN_SPEECH_SAMPLES
                    || state.speechVoicedSamples < MIN_VOICED_SAMPLES) {
                speechDiscardedShort.incrementAndGet();
                state.speechBuffer.clear();
                state.speechStartAt = -1;
                state.lastVoiceAt = -1;
                state.speechVoicedSamples = 0;
                return;
            }
            short[] pcm = new short[state.speechBuffer.size()];
            int i = 0;
            for (short sample : state.speechBuffer) pcm[i++] = sample;
            long startAt = state.speechStartAt;
            long endAt = Math.max(state.lastVoiceAt, state.speechStartAt);
            state.speechBuffer.clear();
            state.speechStartAt = -1;
            state.lastVoiceAt = -1;
            state.speechVoicedSamples = 0;
            String language = cfg.language();
            speechSubmitted.incrementAndGet();
            try {
                speechWorker.execute(() -> {
                    try {
                        var result = speech.transcribe(pcm, language);
                        if (result.isEmpty()) {
                            speechNoResult.incrementAndGet();
                            return;
                        }
                        var tr = result.get();
                        long seq;
                        synchronized (state) {
                            seq = ++state.captionSeq;
                        }
                        captions.publish(new AudioCaptionService.CaptionCue(did, seq, startAt, endAt,
                                tr.text(), tr.language(), tr.confidence(), true));
                        captionsPublished.incrementAndGet();
                    } catch (Throwable error) {
                        speechNoResult.incrementAndGet();
                        lastAudioError = "语音识别异常：" + error;
                    }
                });
            } catch (RejectedExecutionException ignored) {
                // 服务关闭中
            }
        }
    }

    private static double rms(short[] pcm) {
        if (pcm == null || pcm.length == 0) return 0.0;
        double sum = 0.0;
        for (short sample : pcm) {
            double v = sample / 32768.0;
            sum += v * v;
        }
        return Math.sqrt(sum / pcm.length);
    }

    private void analyzeWindow(String did, State state, short[] window, long start, long end) {
        windowsAnalyzed.incrementAndGet();
        AtomicBoolean busy = classifyBusy.computeIfAbsent(did, ignored -> new AtomicBoolean(false));
        if (!busy.compareAndSet(false, true)) {
            return; // 上一窗口仍在推理时丢弃本窗口，避免队列堆积拖慢音频包处理
        }
        try {
            classifyWorker.execute(() -> {
                try {
                    List<Classification> results;
                    try {
                        results = classifier.classify(window);
                    } catch (Throwable error) {
                        log.warn("[{}] 音频分类失败：{}", did, error.toString());
                        results = List.of();
                    }
                    synchronized (state) {
                        applyClassifications(did, state, results, start, end, settings.audioSettings());
                    }
                } finally {
                    busy.set(false);
                }
            });
        } catch (RejectedExecutionException ignored) {
            busy.set(false);
        }
    }

    private void applyClassifications(String did, State state, List<Classification> results,
                                      long start, long end, AudioSettings cfg) {
        Set<String> matched = new HashSet<>();
        for (Classification result : results) {
            if (result == null || result.type() == null || result.score() < cfg.threshold()) continue;
            if ("baby_cry".equals(result.type())) {
                if (cfg.babyCryEnabled()) matched.add("baby_cry");
            } else if ("cat_meow".equals(result.type())) {
                if (cfg.catMeowEnabled()) matched.add("cat_meow");
            }
        }
        for (String type : List.of("baby_cry", "cat_meow")) {
            ArrayDeque<Boolean> votes = state.votes.computeIfAbsent(type, ignored -> new ArrayDeque<>());
            votes.addLast(matched.contains(type));
            while (votes.size() > 3) votes.removeFirst();
            if (!matched.contains(type)) {
                continue;
            }
            int positive = 0;
            for (Boolean vote : votes) {
                if (Boolean.TRUE.equals(vote)) positive++;
            }
            if (positive >= 2) {
                double score = 0.0;
                for (Classification result : results) {
                    if (result != null && type.equals(result.type())) {
                        score = Math.max(score, result.score());
                    }
                }
                AudioEventStore.AudioEvent event = eventStore.record(did, type, start, end, score,
                        "audio-classifier-v1", 1, cfg.cooldownSec());
                Long previous = state.publishedEventIds.put(type, event.id());
                if ((previous == null || previous != event.id()) && captions != null) {
                    long seq = ++state.captionSeq;
                    captions.publish(new AudioCaptionService.CaptionCue(did, seq, event.startAt(),
                            event.endAt(), "", "auto", event.score(), true, type));
                }
            }
        }
    }

    private static final class State {
        final ArrayDeque<Short> buffer = new ArrayDeque<>();
        final ArrayDeque<Short> speechBuffer = new ArrayDeque<>();
        final Map<String, ArrayDeque<Boolean>> votes = new ConcurrentHashMap<>();
        final Map<String, Long> publishedEventIds = new ConcurrentHashMap<>();
        long lastTimestamp = -1;
        long speechStartAt = -1;
        long lastVoiceAt = -1;
        long speechVoicedSamples;
        long tsRawBase = -1;
        long tsWallBase;
        long captionSeq;
        private OpusAudioDecoder opusDecoder;

        synchronized OpusAudioDecoder opusDecoder() {
            if (opusDecoder == null) {
                opusDecoder = new OpusAudioDecoder();
            }
            return opusDecoder;
        }

        synchronized void closeDecoder() {
            if (opusDecoder != null) {
                opusDecoder.close();
                opusDecoder = null;
            }
        }

        synchronized void reset() {
            buffer.clear(); speechBuffer.clear(); votes.clear(); publishedEventIds.clear(); lastTimestamp = -1;
            speechStartAt = -1; lastVoiceAt = -1; speechVoicedSamples = 0;
            tsRawBase = -1; tsWallBase = 0;
        }

        /** 部分机型音频时间戳是设备低 32 位毫秒时钟，映射为当前 epoch 毫秒，供字幕/回放/成片按时间检索。 */
        synchronized long wallTime(long raw) {
            long now = System.currentTimeMillis();
            if (Math.abs(raw - now) <= 86_400_000L) {
                return raw;
            }
            if (tsRawBase < 0 || raw < tsRawBase) {
                tsRawBase = raw;
                tsWallBase = now;
            }
            return tsWallBase + (raw - tsRawBase);
        }
    }
}
