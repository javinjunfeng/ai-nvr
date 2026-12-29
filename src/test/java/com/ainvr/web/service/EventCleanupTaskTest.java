package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import com.ainvr.store.MotionSettings;
import com.ainvr.store.PresenceSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EventCleanupTaskTest {

    @Test
    void onlyActiveWindowRemovesExpiredEventsAndNotifiesClipListener(@TempDir Path dir) throws Exception {
        Path snapshot = dir.resolve("events/snapshots/old.jpg");
        Files.createDirectories(snapshot.getParent());
        Files.writeString(snapshot, "old");
        Files.writeString(dir.resolve("events/events.jsonl"), """
                {"op":"add","event":{"id":1,"snapshot":"old.jpg","createdAt":1}}
                """);
        EventStore events = new EventStore(dir);
        var recent = events.add("d1", "客厅", "motion", "info", "最近", 0.2, null, List.of());
        List<Long> removed = new ArrayList<>();
        events.addDeleteListener(removed::add);
        AppSettingsStore settings = new AppSettingsStore(dir);
        EventCleanupTask task = new EventCleanupTask(settings, events, mock(AiDetectService.class));
        long noon = LocalDate.now().atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        try {
            task.tick(noon);
            assertEquals(2, events.size());
            settings.saveMotion(new MotionSettings(true, 0.12, 2, 30, 2, 8,
                    1, 0, List.of(), false, 20, true, 660, 780));
            task.tick(noon - 7_200_000L);
            assertEquals(2, events.size());
            task.tick(noon);
            task.tick(noon);
            assertEquals(List.of(1L), removed);
            assertFalse(Files.exists(snapshot));
            EventStore reloaded = new EventStore(dir);
            assertEquals(1, reloaded.size());
            assertTrue(reloaded.find(recent.id()).isPresent());
        } finally {
            task.shutdown();
        }
    }

    @Test
    void presenceOnlyAppliesRetentionOnceAiIsReady(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("events"));
        Files.writeString(dir.resolve("events/events.jsonl"), """
                {"op":"add","event":{"id":1,"type":"stationary","createdAt":1}}
                """);
        AppSettingsStore settings = new AppSettingsStore(dir);
        settings.savePresence(new PresenceSettings(true, false, 30, 120, 5, List.of()));
        EventStore events = new EventStore(dir);
        AiDetectService ai = mock(AiDetectService.class);
        EventCleanupTask task = new EventCleanupTask(settings, events, ai);
        try {
            task.tick(System.currentTimeMillis());
            assertEquals(1, events.size());
            when(ai.modelReady()).thenReturn(true);
            task.tick(System.currentTimeMillis());
            assertEquals(0, events.size());
        } finally {
            task.shutdown();
        }
    }
}
