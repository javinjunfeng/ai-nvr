package com.ainvr.web.service;

import com.ainvr.store.DataDir;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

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
}
