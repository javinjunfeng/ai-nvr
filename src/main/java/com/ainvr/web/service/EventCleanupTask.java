package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import com.ainvr.store.MotionSettings;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
public class EventCleanupTask {

    private static final Logger log = LoggerFactory.getLogger(EventCleanupTask.class);
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "event-cleanup");
        thread.setDaemon(true);
        return thread;
    });
    private final AppSettingsStore settings;
    private final EventStore events;
    private final AiDetectService ai;

    public EventCleanupTask(AppSettingsStore settings, EventStore events, AiDetectService ai) {
        this.settings = settings;
        this.events = events;
        this.ai = ai;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        executor.scheduleWithFixedDelay(() -> tick(System.currentTimeMillis()), 5, 60, TimeUnit.SECONDS);
    }

    void tick(long now) {
        try {
            MotionSettings motion = settings.motion();
            if (motion.inActiveWindow(now) && (motion.enabled()
                    || (settings.presenceSettings().enabled() && settings.aiSettings().enabled() && ai.modelReady()))) {
                events.purge(motion.maxEvents(), motion.retentionDays());
            }
        } catch (RuntimeException exception) {
            log.warn("事件清理失败，下轮重试", exception);
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
