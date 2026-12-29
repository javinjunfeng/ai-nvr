package com.ainvr.web.service;

import com.ainvr.model.CameraDevice;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import com.ainvr.store.MotionZone;
import com.ainvr.store.PresenceSettings;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Service
public class PresenceService {
    private static final Logger log = LoggerFactory.getLogger(PresenceService.class);
    private static final long MAX_FRAME_AGE_MS = 2000;
    private final AppSettingsStore settings;
    private final DeviceCatalog catalog;
    private final LiveFrameService frames;
    private final AiDetectService ai;
    private final EventStore events;
    private final SessionHolder session;
    private final MiotSleepService sleep;
    private final MotionDetector motion;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "ainvr-presence");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, CameraState> cameras = new HashMap<>();
    private PresenceSettings previous;
    private long lastRun;

    public PresenceService(AppSettingsStore settings, DeviceCatalog catalog, LiveFrameService frames,
                           AiDetectService ai, EventStore events, SessionHolder session,
                           MiotSleepService sleep, MotionDetector motion) {
        this.settings = settings;
        this.catalog = catalog;
        this.frames = frames;
        this.ai = ai;
        this.events = events;
        this.session = session;
        this.sleep = sleep;
        this.motion = motion;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        executor.scheduleWithFixedDelay(() -> {
            try {
                tick(Clock.systemUTC());
            } catch (RuntimeException failure) {
                cameras.clear();
                log.warn("人员检测巡检失败，下轮重试", failure);
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    void tick(Clock clock) {
        long now = clock.millis();
        PresenceSettings config = settings.presenceSettings();
        if (!config.equals(previous) || now < lastRun) {
            cameras.clear();
            previous = config;
            lastRun = 0;
        }
        if (!config.enabled() || !session.isLoggedIn() || !settings.aiSettings().enabled()
                || !settings.motion().inActiveWindow(now)) {
            cameras.clear();
            lastRun = 0;
            return;
        }
        if (lastRun != 0 && now - lastRun < config.sampleSec() * 1000L) {
            return;
        }
        lastRun = now;
        if (!ai.modelReady()) {
            cameras.clear();
            return;
        }
        Map<String, List<MotionZone>> zones = settings.motionExcludeZones();
        Set<String> active = new HashSet<>();
        for (CameraDevice device : catalog.all()) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            String did = device.did();
            if (!device.online() || !config.covers(did) || Boolean.TRUE.equals(sleep.sleeping(did))
                    || motion.silentUntilMs(did) > clock.millis()) {
                continue;
            }
            active.add(did);
            try {
                sample(device, config, zones.getOrDefault(did, List.of()), clock);
            } catch (Exception failure) {
                cameras.remove(did);
                log.debug("[{}] 人员检测失败，重置计时并跳过该路", did, failure);
            }
        }
        cameras.keySet().retainAll(active);
    }

    private void sample(CameraDevice device, PresenceSettings config, List<MotionZone> zones,
                        Clock clock) throws Exception {
        String did = device.did();
        LiveFrameService.Sample frame = frames.latestSample(did);
        long now = clock.millis();
        long silentUntil = motion.silentUntilMs(did);
        if (frame == null || frame.capturedAtMs() > now || now - frame.capturedAtMs() > MAX_FRAME_AGE_MS
                || frame.capturedAtMs() <= silentUntil) {
            cameras.remove(did);
            return;
        }
        CameraState state = cameras.get(did);
        if (state == null || state.stream != frame.stream() || !zones.equals(state.zones)
                || state.capturedAtMs <= silentUntil) {
            state = new CameraState(frame.stream(), zones);
            cameras.put(did, state);
        } else if (frame.capturedAtMs() <= state.capturedAtMs) {
            return;
        }
        state.capturedAtMs = frame.capturedAtMs();
        List<Map<String, Object>> people = new ArrayList<>();
        for (var detection : ai.detect(frame.jpeg())) {
            if (detection != null && "person".equals(detection.get("type"))) {
                people.add(new LinkedHashMap<>(detection));
            }
        }
        var alerts = state.tracker.update(frame.capturedAtMs(), people, config);
        if (alerts.isEmpty()) {
            return;
        }
        if (settings.recognitionSettings().personRecognitionEnabled()) {
            if (!canReport(did, frame.capturedAtMs(), config, clock)) {
                cameras.remove(did);
                return;
            }
            try {
                ai.identifyPresence(frame.jpeg(), people);
            } catch (RuntimeException | LinkageError failure) {
                log.debug("[{}] 人脸识别失败，保留人员告警", did, failure);
            }
        }
        for (var alert : alerts) {
            if (!canReport(did, frame.capturedAtMs(), config, clock)) {
                cameras.remove(did);
                return;
            }
            var detection = new LinkedHashMap<>(alert.detection());
            detection.put("durationSec", alert.durationSec());
            String title = ("stationary".equals(alert.type()) ? "人员静止 " : "人员滞留 ") + alert.durationSec() + " 秒";
            if (detection.get("identityName") instanceof String name && !name.isBlank()) {
                title += "（" + name + "）";
            }
            double score = ((Number) detection.get("score")).doubleValue();
            events.add(did, device.name(), alert.type(), "warn", title, score, frame.jpeg(), List.of(detection));
        }
    }

    private boolean canReport(String did, long capturedAtMs, PresenceSettings config, Clock clock) {
        return !Thread.currentThread().isInterrupted() && session.isLoggedIn()
                && config.equals(settings.presenceSettings()) && settings.aiSettings().enabled()
                && settings.motion().inActiveWindow(clock.millis()) && motion.silentUntilMs(did) < capturedAtMs;
    }

    private static final class CameraState {
        final Object stream;
        final List<MotionZone> zones;
        final PresenceTracker tracker;
        long capturedAtMs;

        CameraState(Object stream, List<MotionZone> zones) {
            this.stream = stream;
            this.zones = zones;
            this.tracker = new PresenceTracker(zones);
        }
    }
}
