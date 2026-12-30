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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 独立音频分析服务。默认关闭，启用后复用 StreamHub 订阅，不影响视频消费者。 */
@Service
public class AudioAnalysisService {
    public record Classification(String type, double score) {}
    public interface Classifier { List<Classification> classify(short[] pcm16k); }

    private static final int WINDOW = 24_000;
    private static final int HOP = 12_000;
    private static final int MAX_BUFFER = 480_000;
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

    public AudioAnalysisService(StreamHub hub, CameraConnector connector, DeviceCatalog catalog,
                                AppSettingsStore settings, AudioEventStore eventStore) {
        this(hub, connector, catalog, settings, eventStore, pcm -> List.of(), null, null);
    }

    @Autowired
    public AudioAnalysisService(StreamHub hub, CameraConnector connector, DeviceCatalog catalog,
                                AppSettingsStore settings, AudioEventStore eventStore,
                                SpeechToTextService speech, AudioCaptionService captions) {
        this(hub, connector, catalog, settings, eventStore, pcm -> List.of(), speech, captions);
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
    }

    @PreDestroy
    public void shutdown() {
        for (String did : new ArrayList<>(sinks.keySet())) stop(did);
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
        return Map.of("enabled", settings.audioSettings().enabled(), "subscriptions", sinks.size(),
                "classifier", classifier.getClass().getSimpleName());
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
        } catch (RuntimeException ignored) {
            state.reset();
        }
    }

    private void stop(String did) {
        StreamSink sink = sinks.remove(did);
        if (sink != null) hub.unsubscribe(did, sink);
        State state = states.get(did);
        if (state != null) state.reset();
    }

    private void process(String did, State state, MissPacket packet) {
        if (packet == null || packet.isVideo()) return;
        short[] samples = AudioDecoder.decode(packet);
        if (samples.length == 0) return;
        synchronized (state) {
            if (state.lastTimestamp >= 0 && packet.timestampMs() + 100 < state.lastTimestamp) state.reset();
            state.lastTimestamp = packet.timestampMs();
            for (short sample : samples) state.buffer.addLast(sample);
            while (state.buffer.size() > MAX_BUFFER) state.buffer.removeFirst();
            processSpeech(did, state, samples, packet.timestampMs());
            while (state.buffer.size() >= WINDOW) {
                short[] window = new short[WINDOW];
                int i = 0;
                for (short sample : state.buffer) {
                    if (i == WINDOW) break;
                    window[i++] = sample;
                }
                long end = Math.max(0, packet.timestampMs());
                long start = Math.max(0, end - 1500);
                analyzeWindow(did, state, window, start, end);
                for (int n = 0; n < HOP && !state.buffer.isEmpty(); n++) state.buffer.removeFirst();
            }
        }
    }

    private void processSpeech(String did, State state, short[] samples, long timestampMs) {
        AudioSettings cfg = settings.audioSettings();
        if (!cfg.asrEnabled() || speech == null || captions == null) return;
        boolean voice = VoiceActivityDetector.hasVoice(samples, 0.015);
        if (voice) {
            for (short sample : samples) state.speechBuffer.addLast(sample);
            while (state.speechBuffer.size() > 240_000) state.speechBuffer.removeFirst();
            state.lastVoiceAt = timestampMs;
            state.speechStartAt = state.speechStartAt < 0
                    ? Math.max(0, timestampMs - samples.length * 1000L / 16_000L) : state.speechStartAt;
        } else if (state.speechStartAt >= 0 && timestampMs - state.lastVoiceAt >= 500
                && state.speechBuffer.size() >= 80_000) {
            short[] pcm = new short[state.speechBuffer.size()];
            int i = 0;
            for (short sample : state.speechBuffer) pcm[i++] = sample;
            speech.transcribe(pcm, cfg.language()).ifPresent(result -> {
                long end = Math.max(state.lastVoiceAt, state.speechStartAt);
                captions.publish(new AudioCaptionService.CaptionCue(did, ++state.captionSeq,
                        state.speechStartAt, end, result.text(), result.language(),
                        result.confidence(), true));
            });
            state.speechBuffer.clear();
            state.speechStartAt = -1;
            state.lastVoiceAt = -1;
        }
    }

    private void analyzeWindow(String did, State state, short[] window, long start, long end) {
        AudioSettings cfg = settings.audioSettings();
        for (Classification result : classifier.classify(window)) {
            if (result == null || result.type() == null || result.score() < cfg.threshold()) continue;
            if ("baby_cry".equals(result.type()) && !cfg.babyCryEnabled()) continue;
            if ("cat_meow".equals(result.type()) && !cfg.catMeowEnabled()) continue;
            if (!"baby_cry".equals(result.type()) && !"cat_meow".equals(result.type())) continue;
            ArrayDeque<Boolean> votes = state.votes.computeIfAbsent(result.type(), ignored -> new ArrayDeque<>());
            votes.addLast(Boolean.TRUE);
            while (votes.size() > 3) votes.removeFirst();
            if (votes.size() >= 2) {
                eventStore.record(did, result.type(), start, end, result.score(), "audio-classifier-v1",
                        1, cfg.cooldownSec());
            }
        }
        for (ArrayDeque<Boolean> votes : state.votes.values()) {
            votes.addLast(Boolean.FALSE);
            while (votes.size() > 3) votes.removeFirst();
        }
    }

    private static final class State {
        final ArrayDeque<Short> buffer = new ArrayDeque<>();
        final ArrayDeque<Short> speechBuffer = new ArrayDeque<>();
        final Map<String, ArrayDeque<Boolean>> votes = new ConcurrentHashMap<>();
        long lastTimestamp = -1;
        long speechStartAt = -1;
        long lastVoiceAt = -1;
        long captionSeq;
        synchronized void reset() {
            buffer.clear(); speechBuffer.clear(); votes.clear(); lastTimestamp = -1;
            speechStartAt = -1; lastVoiceAt = -1;
        }
    }
}
