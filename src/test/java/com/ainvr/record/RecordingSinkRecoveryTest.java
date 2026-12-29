package com.ainvr.record;

import com.ainvr.miss.MissPacket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecordingSinkRecoveryTest {
    @TempDir Path directory;
    private final Clock clock = mock(Clock.class);
    private final byte[] frame = HexFormat.of().parseHex("000000016742001ef40501ec800000000168ebecb22c000000016588840010");

    @Test
    void writeFailureRetriesOnSameSubscriptionAfterBackoff() throws Exception {
        when(clock.millis()).thenReturn(1000L);
        Path conflict = Files.createFile(directory.resolve("demo"));
        try (var sink = new RecordingSink("12345", directory.toFile(), "demo", 60, null, clock)) {
            sink.onReset(1);
            sink.onPacket(new MissPacket(4, 1, 0, 1000, frame), 1);
            await().atMost(Duration.ofSeconds(5)).until(() -> !sink.health().healthy());
            sink.onPacket(new MissPacket(4, 2, 0, 2000, frame), 1);
            assertEquals(3000, sink.health().retryAt());
            Files.delete(conflict);
            when(clock.millis()).thenReturn(2999L);
            sink.onPacket(new MissPacket(4, 3, 0, 3000, frame), 1);
            assertFalse(Files.exists(conflict));
            when(clock.millis()).thenReturn(3000L);
            for (int sequence = 4; sequence < 24; sequence++) {
                sink.onPacket(new MissPacket(4, sequence, 0, sequence * 1000L, frame), 1);
            }
            await().atMost(Duration.ofSeconds(5)).until(() -> sink.health().lastWriteMs() > 0);
            assertEquals("writing", sink.health().state());
        }
        try (var paths = Files.walk(directory)) {
            Path recording = paths.filter(path -> path.toString().endsWith(".mp4")).findFirst().orElseThrow();
            assertTrue(Files.size(recording) > 0);
        }
    }

    @Test
    void noFramesStallAndCloseCancelsPendingRetry() throws Exception {
        Path conflict = Files.createFile(directory.resolve("invalid"));
        when(clock.millis()).thenReturn(1000L);
        var sink = new RecordingSink("12345", conflict.toFile(), "demo", 60, null, clock);
        sink.onReset(1);
        assertEquals("starting", sink.health().state());
        when(clock.millis()).thenReturn(62000L);
        assertEquals("stalled", sink.health().state());
        sink.onPacket(new MissPacket(4, 1, 0, 1000, frame), 1);
        assertEquals(64000L, sink.health().retryAt());
        when(clock.millis()).thenReturn(64000L);
        sink.onPacket(new MissPacket(4, 2, 0, 2000, frame), 1);
        assertEquals(68000L, sink.health().retryAt());
        sink.close();
        Files.delete(conflict);
        when(clock.millis()).thenReturn(69000L);
        sink.onPacket(new MissPacket(4, 3, 0, 3000, frame), 1);
        assertFalse(Files.exists(conflict));
    }
}
