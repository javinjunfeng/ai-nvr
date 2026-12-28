package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.IdentityStore;
import com.ainvr.store.RecognitionSettings;
import com.ainvr.web.api.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 人脸识别服务：默认关闭、模型缺失状态与无模型注册报错。 */
class FaceRecognitionServiceTest {

    @TempDir
    Path dir;

    @Test
    void disabledByDefaultAndReportsMissingModels() {
        AppSettingsStore settings = new AppSettingsStore(dir);
        IdentityStore identities = new IdentityStore(dir);
        FaceRecognitionService svc = new FaceRecognitionService(identities, settings,
                dir.resolve("models-empty"));
        try {
            assertFalse(settings.recognitionSettings().enabled());
            Map<String, Object> st = svc.status();
            assertFalse((Boolean) st.get("enabled"));
            assertFalse((Boolean) st.get("yunetReady"));
            assertFalse((Boolean) st.get("sfaceReady"));
            assertTrue((Boolean) st.get("enabled") == false);

            IdentityStore.Identity p = identities.create("爸爸", "person");
            ApiException ex = assertThrows(ApiException.class,
                    () -> svc.enroll(p.id(), new byte[]{1, 2, 3}, "upload"));
            assertTrue(ex.getMessage().contains("模型未就绪"));
            assertTrue(svc.recognize(new byte[]{1, 2, 3}).isEmpty());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void settingsClampAndPersist() {
        AppSettingsStore settings = new AppSettingsStore(dir);
        settings.saveRecognitionSettings(new RecognitionSettings(true, 0.99, 0.5, 999));
        RecognitionSettings r = new AppSettingsStore(dir).recognitionSettings();
        assertTrue(r.enabled());
        assertTrue(r.threshold() <= 0.90);
        assertTrue(r.margin() <= 0.30);
        assertTrue(r.minFacePx() <= 240);
    }
}
