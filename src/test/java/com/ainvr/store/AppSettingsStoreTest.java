package com.ainvr.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 按设备清晰度覆盖与云台命令格式的持久化（重启后仍生效 / 可恢复默认）。 */
class AppSettingsStoreTest {

    @TempDir
    Path dir;

    @Test
    void settingsCopiesIsolateImportsExportsAndWrites() {
        AppSettingsStore store = new AppSettingsStore(dir);
        List<String> cameras = new ArrayList<>(List.of("d1"));
        store.importAll(Map.of("motion", Map.of("dids", cameras)));
        assertEquals(List.of("d1"), store.motion().dids());
        cameras.clear();
        Map<String, Object> exported = store.all();
        Map<?, ?> motion = (Map<?, ?>) exported.get("motion");
        ((List<?>) motion.get("dids")).clear();
        motion.clear();
        exported.clear();
        assertEquals(List.of("d1"), store.motion().dids());
        store.saveRtspPort(9555);
        assertEquals(List.of("d1"), new AppSettingsStore(dir).motion().dids());
        assertEquals(9555, store.rtspPort());
    }

    @Test
    void detectsExternalReplacementDeletionAndRecreation() throws Exception {
        AppSettingsStore store = new AppSettingsStore(dir);
        Path file = dir.resolve("settings.json");
        Files.writeString(file, "{\"rtspPort\":9555}");
        assertEquals(9555, store.rtspPort());
        Path replacement = dir.resolve("replacement.json");
        Files.writeString(replacement, "{\"rtspPort\":9556}");
        if (Files.readAttributes(file, BasicFileAttributes.class).fileKey() != null) {
            Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(file));
        }
        Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING);
        assertEquals(9556, store.rtspPort());
        Files.writeString(file, "{\"rtspPort\":10000}");
        assertEquals(10000, store.rtspPort());
        Files.delete(file);
        assertNull(store.rtspPort());
        Files.writeString(file, "{\"rtspPort\":9557}");
        assertEquals(9557, store.rtspPort());
    }

    @Test
    void sharePublicBaseUrlPersistsAndCanBeCleared() {
        AppSettingsStore store = new AppSettingsStore(dir);
        assertEquals("", store.sharePublicBaseUrl());
        store.saveSharePublicBaseUrl(" http://nas.example.com:9099/ ");
        assertEquals("http://nas.example.com:9099/", store.sharePublicBaseUrl());
        assertEquals("http://nas.example.com:9099/", new AppSettingsStore(dir).sharePublicBaseUrl());
        store.saveSharePublicBaseUrl("");
        assertEquals("", store.sharePublicBaseUrl());
    }

    @Test
    void failedSaveDoesNotPublishUnsavedSettings() throws Exception {
        AppSettingsStore store = new AppSettingsStore(dir);
        store.saveDeviceQuality("d1", "2");
        assertEquals("2", store.qualityFor("d1"));
        Files.createDirectory(dir.resolve("settings.json.tmp"));
        assertThrows(RuntimeException.class, () -> store.saveDeviceQuality("d1", "1"));
        assertEquals("2", store.qualityFor("d1"));
        assertEquals("2", new AppSettingsStore(dir).qualityFor("d1"));
    }

    @Test
    void deviceQualityPersistsAndCanBeReset() {
        AppSettingsStore store = new AppSettingsStore(dir);
        assertNull(store.qualityFor("d1"));

        store.saveDeviceQuality("d1", "2");
        store.saveDeviceQuality("d2", "SD");
        AppSettingsStore reloaded = new AppSettingsStore(dir);
        assertEquals("2", reloaded.qualityFor("d1"));
        assertEquals("sd", reloaded.qualityFor("d2"));
        assertEquals(2, reloaded.deviceQuality().size());

        store.saveDeviceQuality("d1", "default");
        assertNull(new AppSettingsStore(dir).qualityFor("d1"));
        assertEquals("sd", new AppSettingsStore(dir).qualityFor("d2"));
    }

    @Test
    void ptzModeDefaultsToAutoAndSupportsOverride() {
        AppSettingsStore store = new AppSettingsStore(dir);
        assertEquals("auto", store.ptzMode());
        store.savePtzMode("operation");
        assertEquals("operation", new AppSettingsStore(dir).ptzMode());
        store.savePtzMode("direction");
        assertEquals("direction", new AppSettingsStore(dir).ptzMode());
        store.savePtzMode("auto");
        assertEquals("auto", new AppSettingsStore(dir).ptzMode());
        store.savePtzMode("bad-value");
        assertEquals("auto", new AppSettingsStore(dir).ptzMode());
    }

    @Test
    void otherSettingsAreNotOverwritten() {
        AppSettingsStore store = new AppSettingsStore(dir);
        store.saveHls(3, 8, 30, true, false);
        store.saveDeviceQuality("d1", "1");
        assertEquals(Integer.valueOf(30), new AppSettingsStore(dir).hlsIdleSec());
        assertEquals("1", new AppSettingsStore(dir).qualityFor("d1"));
    }

    /** v1.2.22 RTSP 访问令牌：设置 / 重启读回 / 清除，且不影响其他键。 */
    @Test
    void rtspTokenPersistsAndCanBeCleared() {
        AppSettingsStore store = new AppSettingsStore(dir);
        assertNull(store.rtspToken());

        store.saveRtspToken(" my-secret ");
        assertEquals("my-secret", new AppSettingsStore(dir).rtspToken());

        // 清除（null / 空白 / "-" 由调用方归一为 null）后其他设置不受影响
        store.saveHls(3, 8, 30, true, false);
        store.saveRtspToken(null);
        assertNull(new AppSettingsStore(dir).rtspToken());
        assertEquals(Integer.valueOf(30), new AppSettingsStore(dir).hlsIdleSec());

        store.saveRtspToken("tok2");
        store.saveRtspToken("   ");
        assertNull(new AppSettingsStore(dir).rtspToken());
    }
}
