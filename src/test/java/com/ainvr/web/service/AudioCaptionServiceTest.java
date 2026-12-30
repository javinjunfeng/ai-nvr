package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.DataDir;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioCaptionServiceTest {

    @TempDir
    Path temp;

    @AfterEach
    void cleanup() {
        System.clearProperty("ainvr.data.dir");
        DataDir.resetForTest();
    }

    @Test
    void persistsQueriesAndExportsRelativeCues() {
        System.setProperty("ainvr.data.dir", temp.toString());
        DataDir.resetForTest();
        AudioCaptionService service = new AudioCaptionService();
        service.publish(new AudioCaptionService.CaptionCue("cam", 1, 1_700_000_000_000L,
                1_700_000_000_900L, "宝宝在说话", "zh", 0.91, true));

        List<AudioCaptionService.CaptionCue> found = service.query("cam", 1_700_000_000_000L,
                1_700_000_001_000L, 20);
        assertEquals(1, found.size());
        assertEquals("宝宝在说话", found.get(0).text());
        assertTrue(service.webVtt("cam", 1_700_000_000_000L,
                1_700_000_001_000L, 20).contains("00:00:00.000 --> 00:00:00.900"));
        assertTrue(service.srt("cam", 1_700_000_000_000L,
                1_700_000_001_000L, 20).contains("00:00:00,000 --> 00:00:00,900"));
        service.shutdown();
    }

    @Test
    void persistsUnderConfiguredMonitorDataRoot() throws Exception {
        System.setProperty("ainvr.data.dir", temp.toString());
        DataDir.resetForTest();
        Path mediaRoot = temp.resolve("media");
        AppSettingsStore settings = new AppSettingsStore(temp);
        settings.saveMonitorDataRoot(mediaRoot.toString());
        AudioCaptionService service = new AudioCaptionService(settings);
        service.publish(new AudioCaptionService.CaptionCue("cam", 1, 1_700_000_000_000L,
                1_700_000_001_000L, "你好世界", "zh", 0.9, true));
        Path dayDir = mediaRoot.resolve("字幕");
        assertTrue(Files.isDirectory(dayDir), "字幕应写入监控数据根目录/字幕");
        assertEquals(1, service.query("cam", 1_700_000_000_000L,
                1_700_000_010_000L, 10).size());
        service.shutdown();
    }

    @Test
    void eventOnlyCueIsPushedButNotPersistedAsCaption() {
        System.setProperty("ainvr.data.dir", temp.toString());
        DataDir.resetForTest();
        AudioCaptionService service = new AudioCaptionService();
        AtomicReference<AudioCaptionService.CaptionCue> seen = new AtomicReference<>();
        service.addListener("cam", seen::set);
        service.publish(new AudioCaptionService.CaptionCue("cam", 7, 1_700_000_000_000L,
                1_700_000_001_500L, "", "auto", 0.88, true, "baby_cry"));

        assertEquals("baby_cry", seen.get().eventType());
        assertEquals("baby_cry", seen.get().asMap().get("eventType"));
        assertTrue(service.query("cam", 1_700_000_000_000L, 1_700_000_010_000L, 20).isEmpty());
        service.shutdown();
    }
}
