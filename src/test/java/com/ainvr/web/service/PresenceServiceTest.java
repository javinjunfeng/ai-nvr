package com.ainvr.web.service;

import com.ainvr.model.CameraDevice;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import com.ainvr.store.MotionSettings;
import com.ainvr.store.MotionZone;
import com.ainvr.store.PresenceSettings;
import com.ainvr.store.RecognitionSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PresenceServiceTest {
    private static final String DID = "camera-a";
    private static final long START = 1_800_000_000_000L;
    private static final PresenceSettings BOTH = new PresenceSettings(true, true, 10, 15, 5, List.of(DID));
    private static final byte[] JPEG = {42, 43};
    private final LiveFrameService frames = mock(LiveFrameService.class);
    private final AiDetectService ai = mock(AiDetectService.class);
    private final DeviceCatalog catalog = mock(DeviceCatalog.class);
    private final MiotSleepService sleep = mock(MiotSleepService.class);
    private final SessionHolder session = mock(SessionHolder.class);
    private final MotionDetector motion = mock(MotionDetector.class);
    private final Object stream = new Object();
    private AppSettingsStore settings;
    private EventStore events;
    private PresenceService service;

    @BeforeEach
    void setup(@TempDir Path dir) throws Exception {
        settings = new AppSettingsStore(dir);
        events = new EventStore(dir);
        when(catalog.all()).thenReturn(List.of(camera(DID, true), camera("camera-b", true), camera("camera-c", false)));
        when(session.isLoggedIn()).thenReturn(true);
        when(ai.modelReady()).thenReturn(true);
        when(ai.detect(JPEG)).thenReturn(List.of(Map.of("type", "person", "score", 0.88,
                "box", List.of(0.1, 0.3, 0.7, 0.5))));
        service = new PresenceService(settings, catalog, frames, ai, events, session, sleep, motion);
    }

    @AfterEach
    void close() {
        service.shutdown();
    }

    private static CameraDevice camera(String did, boolean online) {
        return new CameraDevice(did, "门口", "test", "", "", online);
    }

    private void tick(int seconds) {
        service.tick(Clock.fixed(Instant.ofEpochMilli(START + seconds * 1000L), ZoneOffset.UTC));
    }

    private void sample(int seconds, Object source) {
        when(frames.latestSample(DID)).thenReturn(new LiveFrameService.Sample(JPEG, START + seconds * 1000L, source));
        tick(seconds);
    }

    @Test
    void sharesInferenceAndSavesSnapshotWithoutMotionOrIdentityRecognition() throws Exception {
        settings.savePresence(BOTH);
        assertFalse(settings.motion().enabled());
        sample(0, stream);
        tick(1);
        sample(5, stream);
        sample(10, stream);
        sample(15, stream);
        sample(20, stream);
        verify(ai, times(5)).detect(JPEG);
        verify(ai, never()).identifyPresence(any(), anyList());
        verify(frames, never()).latestSample("camera-b");
        assertEquals(2, events.size());
        var first = events.find(1).orElseThrow();
        assertEquals("stationary", first.type());
        assertEquals("warn", first.level());
        assertEquals(0.88, first.score());
        assertEquals(10L, first.detections().get(0).get("durationSec"));
        assertArrayEquals(JPEG, events.snapshot(first.id()));
        assertEquals("loitering", events.find(2).orElseThrow().type());
    }

    @Test
    void recognizesOnlyAlertFrameOnceAndBindsEachIdentityToItsOwnTrack() throws Exception {
        settings.savePresence(new PresenceSettings(true, true, 10, 10, 5, List.of(DID)));
        settings.saveRecognitionSettings(new RecognitionSettings(true, 0.55, 0.05, 32));
        var faces = mock(FaceRecognitionService.class);
        var localAi = spy(new AiDetectService(settings, events, faces, null));
        doReturn(true).when(localAi).modelReady();
        doReturn(List.of(
                Map.of("type", "person", "score", 0.89, "box", List.of(0.1, 0.1, 0.7, 0.3)),
                Map.of("type", "person", "score", 0.8, "box", List.of(0.1, 0.6, 0.7, 0.8))
        )).when(localAi).detect(JPEG);
        when(faces.recognize(JPEG)).thenReturn(List.of(
                new FaceRecognitionService.FaceMatch(65, 15, 10, 12, 0.99f, 100, 100, false, "", "", 0.1, 0.05),
                new FaceRecognitionService.FaceMatch(15, 15, 10, 12, 0.97f, 100, 100, true, "id1", "家人", 0.8, 0.2)
        ));
        service.shutdown();
        service = new PresenceService(settings, catalog, frames, localAi, events, session, sleep, motion);
        try {
            sample(0, stream);
            sample(5, stream);
            verifyNoInteractions(faces);
            sample(10, stream);
            sample(15, stream);
            verify(faces, times(1)).recognize(JPEG);
            verify(localAi, times(4)).detect(JPEG);
            assertEquals(4, events.size());
            for (long index = 1; index <= 4; index++) {
                var event = events.find(index).orElseThrow();
                var detection = event.detections().get(0);
                boolean known = event.score() == 0.89;
                String name = known ? "家人" : "陌生人";
                assertEquals(known, detection.get("known"));
                assertEquals(known ? "id1" : "", detection.get("identityId"));
                assertEquals("person", detection.get("identityKind"));
                assertTrue(event.title().endsWith("（" + name + "）"));
                assertEquals(List.of(name), EventIdentities.names(event));
            }
            var query = EventStore.Filter.search(null, null, null, null, null, null, null,
                    "家人", null, null, 20, 0);
            assertEquals(2, events.list(query).total());
        } finally {
            localAi.shutdown();
        }
    }

    @Test
    void cancelledPresenceSkipsFaceInferenceAfterDetection() throws Exception {
        settings.savePresence(BOTH);
        settings.saveRecognitionSettings(new RecognitionSettings(true, 0.55, 0.05, 32));
        sample(0, stream);
        sample(5, stream);
        when(ai.detect(JPEG)).thenAnswer(call -> {
            settings.savePresence(PresenceSettings.DEFAULTS);
            return List.of(Map.of("type", "person", "score", 0.88, "box", List.of(0.1, 0.3, 0.7, 0.5)));
        });
        sample(10, stream);
        verify(ai, never()).identifyPresence(any(), anyList());
        assertEquals(0, events.size());
    }

    @Test
    void recognitionFailureAndMissingFacesLeaveAlertsUnlabelled() {
        settings.savePresence(BOTH);
        settings.saveRecognitionSettings(new RecognitionSettings(true, 0.55, 0.05, 32));
        doThrow(new IllegalStateException("模型故障")).doNothing().when(ai).identifyPresence(eq(JPEG), anyList());
        sample(0, stream);
        sample(5, stream);
        sample(10, stream);
        sample(15, stream);
        verify(ai, times(2)).identifyPresence(eq(JPEG), anyList());
        assertEquals("人员静止 10 秒", events.find(1).orElseThrow().title());
        assertEquals("人员滞留 15 秒", events.find(2).orElseThrow().title());
        assertTrue(EventIdentities.list(events.find(1).orElseThrow()).isEmpty());
        assertTrue(EventIdentities.list(events.find(2).orElseThrow()).isEmpty());
    }

    @Test
    void skipsSubscriptionsWhenInactive() {
        tick(0);
        settings.savePresence(BOTH);
        settings.saveAi(false, null);
        tick(5);
        settings.saveAi(true, null);
        when(ai.modelReady()).thenReturn(false);
        tick(10);
        when(ai.modelReady()).thenReturn(true);
        when(session.isLoggedIn()).thenReturn(false);
        tick(15);
        when(session.isLoggedIn()).thenReturn(true);
        when(sleep.sleeping(DID)).thenReturn(true);
        tick(20);
        when(sleep.sleeping(DID)).thenReturn(false);
        when(motion.silentUntilMs(DID)).thenReturn(START + 26000);
        tick(25);
        int minute = Instant.ofEpochMilli(START + 30000).atZone(ZoneId.systemDefault()).toLocalTime().toSecondOfDay() / 60;
        settings.saveMotion(new MotionSettings(false, 0.12, 2, 30, 2, 8, 30, 2000, List.of(),
                false, 20, true, (minute + 60) % 1440, (minute + 120) % 1440));
        tick(30);
        verifyNoInteractions(frames);
    }

    @Test
    void neverCarriesTimeAcrossReconnectStaleFrameSleepOrMotorMovement() throws Exception {
        settings.savePresence(BOTH);
        sample(0, stream);
        sample(5, stream);
        Object reconnected = new Object();
        sample(10, reconnected);
        sample(15, reconnected);
        tick(20);
        verify(ai, times(4)).detect(JPEG);
        sample(25, reconnected);
        sample(30, reconnected);
        when(sleep.sleeping(DID)).thenReturn(true);
        tick(35);
        when(sleep.sleeping(DID)).thenReturn(false);
        sample(40, reconnected);
        sample(45, reconnected);
        when(motion.silentUntilMs(DID)).thenReturn(START + 48000);
        sample(50, reconnected);
        sample(55, reconnected);
        assertEquals(0, events.size());
        sample(60, reconnected);
        assertEquals(1, events.size());
    }

    @Test
    void honorsExclusionCentersAndResetsOnRegionOrDeviceChanges() {
        settings.savePresence(new PresenceSettings(true, true, 10, 15, 5, List.of()));
        settings.saveExcludeZones(DID, List.of(new MotionZone(0.35, 0.35, 0.1, 0.1)));
        sample(0, stream);
        sample(5, stream);
        sample(10, stream);
        settings.saveExcludeZones(DID, List.of());
        sample(15, stream);
        sample(20, stream);
        when(catalog.all()).thenReturn(List.of(camera(DID, false)));
        tick(25);
        when(catalog.all()).thenReturn(List.of(camera(DID, true)));
        sample(30, stream);
        sample(35, stream);
        settings.savePresence(BOTH);
        sample(40, stream);
        sample(45, stream);
        assertEquals(0, events.size());
        sample(50, stream);
        assertEquals(1, events.size());
        verify(frames, never()).latestSample("camera-c");
    }
}
