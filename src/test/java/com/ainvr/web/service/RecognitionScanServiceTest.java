package com.ainvr.web.service;

import com.ainvr.model.CameraDevice;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import com.ainvr.web.api.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P3 身份识别触发服务：手动/外部扫描写事件与定时去重。 */
class RecognitionScanServiceTest {

    private byte[] jpeg;

    @TempDir
    Path dir;

    @BeforeEach
    void readFrame() throws IOException {
        try (var frame = getClass().getResourceAsStream("/frames/normal-corridor.jpg")) {
            jpeg = frame.readAllBytes();
        }
    }

    @Test
    void returnsTheExactAnalyzedFrameOnlyWhenRequested() throws Exception {
        var events = new EventStore(dir);
        var catalog = Mockito.mock(DeviceCatalog.class);
        var snapshots = Mockito.mock(SnapshotService.class);
        var ai = Mockito.mock(AiDetectService.class);
        var service = new RecognitionScanService(new AppSettingsStore(dir), events, catalog, snapshots, ai);
        Mockito.when(catalog.findOrRefresh("d1")).thenReturn(new CameraDevice("d1", "客厅", "cam", "", "", true));
        Mockito.when(snapshots.capture("d1")).thenReturn(jpeg);
        Mockito.when(snapshots.captureCached("d1")).thenReturn(jpeg);
        Mockito.when(ai.detectAndRecognize(Mockito.same(jpeg))).thenReturn(List.of(Map.of("type", "person")));

        var result = service.scanDevice("d1", false, true, true);
        assertEquals(Base64.getEncoder().encodeToString(jpeg), result.get("imageBase64"));
        assertEquals(1, ((List<?>) result.get("faces")).size());
        assertNull(result.get("eventId"));
        Mockito.verify(snapshots).capture("d1");
        Mockito.verify(ai).detectAndRecognize(Mockito.same(jpeg));
        assertFalse(service.scanDevice("d1", false, false).containsKey("imageBase64"));
        Mockito.verify(snapshots).captureCached("d1");
        assertEquals(0, events.size());
    }

    @Test
    void invalidUploadAndUnavailableCameraReportDifferentErrors() {
        var events = new EventStore(dir);
        var catalog = Mockito.mock(DeviceCatalog.class);
        var snapshots = Mockito.mock(SnapshotService.class);
        var ai = Mockito.mock(AiDetectService.class);
        var service = new RecognitionScanService(new AppSettingsStore(dir), events, catalog, snapshots, ai);
        Mockito.when(catalog.findOrRefresh("d1")).thenReturn(new CameraDevice("d1", "客厅", "cam", "", "", true));
        byte[] damaged = {1, 2, 3};
        Mockito.when(snapshots.capture("d1")).thenReturn(damaged);
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.scanImage(damaged, null, null, false, false)).getStatus());
        assertEquals(503, assertThrows(ApiException.class,
                () -> service.scanDevice("d1", false, true, true)).getStatus());
        assertEquals(404, assertThrows(ApiException.class,
                () -> service.scanDevice("unknown", false, true, true)).getStatus());
        Mockito.verifyNoInteractions(ai);
        assertEquals(0, events.size());
    }

    @Test
    void scanImageReturnsIdentitiesAndCreatesEvent() throws Exception {
        AppSettingsStore settings = new AppSettingsStore(dir);
        EventStore events = new EventStore(dir);
        DeviceCatalog catalog = Mockito.mock(DeviceCatalog.class);
        SnapshotService snapshots = Mockito.mock(SnapshotService.class);
        AiDetectService aiDetect = Mockito.mock(AiDetectService.class);
        RecognitionScanService svc = new RecognitionScanService(settings, events, catalog, snapshots, aiDetect);

        Map<String, Object> det = new LinkedHashMap<>();
        det.put("type", "person");
        det.put("label", "face");
        det.put("score", 0.91);
        det.put("box", List.of(0.1, 0.2, 0.6, 0.5));
        det.put("identityId", "id-dad");
        det.put("identityName", "爸爸");
        det.put("identityKind", "person");
        det.put("known", true);
        det.put("identityScore", 0.88);
        Mockito.when(aiDetect.detectAndRecognize(Mockito.any())).thenReturn(List.of(det));

        Map<String, Object> r = svc.scanImage(jpeg, "d1", "客厅", false, false);
        assertEquals("d1", r.get("did"));
        assertNull(r.get("eventId"));
        assertEquals(List.of("爸爸"), r.get("identityNames"));
        assertTrue(((List<?>) r.get("faces")).size() == 1);

        Map<String, Object> saved = svc.scanImage(jpeg, "d1", "客厅", true, false);
        assertNotNull(saved.get("eventId"));
        long eventId = ((Number) saved.get("eventId")).longValue();
        EventStore.AlarmEvent e = events.find(eventId).orElseThrow();
        assertEquals("person", e.type());
        assertEquals("识别到 爸爸", e.title());
        assertEquals(1, e.detections().size());
        assertEquals("爸爸", e.detections().get(0).get("identityName"));
    }

    @Test
    void scheduledScanDedupesSameIdentityWithinCooldown() throws Exception {
        AppSettingsStore settings = new AppSettingsStore(dir);
        EventStore events = new EventStore(dir);
        DeviceCatalog catalog = Mockito.mock(DeviceCatalog.class);
        SnapshotService snapshots = Mockito.mock(SnapshotService.class);
        AiDetectService aiDetect = Mockito.mock(AiDetectService.class);
        RecognitionScanService svc = new RecognitionScanService(settings, events, catalog, snapshots, aiDetect);

        Map<String, Object> det = new LinkedHashMap<>();
        det.put("type", "pet");
        det.put("label", "cat");
        det.put("score", 0.82);
        det.put("box", List.of(0.1, 0.2, 0.6, 0.5));
        det.put("identityId", "id-cat");
        det.put("identityName", "咪咪");
        det.put("identityKind", "cat");
        det.put("known", true);
        det.put("identityScore", 0.75);
        Mockito.when(aiDetect.detectAndRecognize(Mockito.any())).thenReturn(List.of(det));

        Map<String, Object> first = svc.scanImage(jpeg, "d1", "客厅", true, true);
        assertNotNull(first.get("eventId"));
        Map<String, Object> second = svc.scanImage(jpeg, "d1", "客厅", true, true);
        assertNull(second.get("eventId"));
        assertEquals(true, second.get("deduped"));
        assertEquals(1, events.size());
        assertEquals("pet", events.list(EventStore.Filter.of(null, null, null, null, null, null, 20, 0))
                .items().get(0).type());
    }
}
