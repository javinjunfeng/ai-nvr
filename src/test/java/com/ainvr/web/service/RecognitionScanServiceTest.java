package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P3 身份识别触发服务：手动/外部扫描写事件与定时去重。 */
class RecognitionScanServiceTest {

    private static final byte[] JPEG = "FAKE-JPEG".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dir;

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

        Map<String, Object> r = svc.scanImage(JPEG, "d1", "客厅", false, false);
        assertEquals("d1", r.get("did"));
        assertNull(r.get("eventId"));
        assertEquals(List.of("爸爸"), r.get("identityNames"));
        assertTrue(((List<?>) r.get("faces")).size() == 1);

        Map<String, Object> saved = svc.scanImage(JPEG, "d1", "客厅", true, false);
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

        Map<String, Object> first = svc.scanImage(JPEG, "d1", "客厅", true, true);
        assertNotNull(first.get("eventId"));
        Map<String, Object> second = svc.scanImage(JPEG, "d1", "客厅", true, true);
        assertNull(second.get("eventId"));
        assertEquals(true, second.get("deduped"));
        assertEquals(1, events.size());
        assertEquals("pet", events.list(EventStore.Filter.of(null, null, null, null, null, null, 20, 0))
                .items().get(0).type());
    }
}
